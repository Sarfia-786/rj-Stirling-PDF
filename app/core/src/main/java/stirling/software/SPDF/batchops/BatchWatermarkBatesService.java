package stirling.software.SPDF.batchops;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.util.Matrix;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchAuditEntry;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobExecutionResult;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRecord;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchStep;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.ConflictException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.ForbiddenTenantException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.NotFoundException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.QuotaExceededException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.TenantUsageSnapshot;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class BatchWatermarkBatesService {

    public static final String EVENT_TYPE_V1 =
            "com.signet.r43.batch_watermarking_bates_merge_engine.v1";

    public static final long DEFAULT_MAX_JOBS_QUOTA = 1_000L;
    public static final long DEFAULT_MAX_PAGES_QUOTA = 50_000L;

    private static final String HMAC_ALG = "HmacSHA256";

    private final BatchWatermarkBatesRepository repository;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;
    private final byte[] hmacKey;
    private final long maxJobsQuota;
    private final long maxPagesQuota;

    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, TenantUsageCounters> usageByTenant =
            new ConcurrentHashMap<>();

    private static final class TenantUsageCounters {
        private final AtomicLong jobsExecuted = new AtomicLong(0L);
        private final AtomicLong pagesProcessed = new AtomicLong(0L);
        private final AtomicLong jobsDeleted = new AtomicLong(0L);
    }

    @Autowired
    public BatchWatermarkBatesService(
            BatchWatermarkBatesRepository repository,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher,
            @Value("${stirling.batchops.hmac-secret:}") String configuredSecret) {
        this(
                repository,
                objectMapper,
                eventPublisher,
                Clock.systemUTC(),
                resolveSecretKey(configuredSecret),
                DEFAULT_MAX_JOBS_QUOTA,
                DEFAULT_MAX_PAGES_QUOTA);
    }

    public BatchWatermarkBatesService(
            BatchWatermarkBatesRepository repository,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher,
            Clock clock,
            byte[] hmacKey,
            long maxJobsQuota,
            long maxPagesQuota) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.eventPublisher = eventPublisher;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 secret key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.maxJobsQuota = maxJobsQuota;
        this.maxPagesQuota = maxPagesQuota;
    }

    public BatchJobExecutionResult executeBatchJob(
            String tenantId, String actorId, BatchJobRequest request) {
        long startNanos = System.nanoTime();
        validateTenantAndActor(tenantId, actorId);
        validateJobRequest(request);

        List<BatchStep> orderedSteps = validateAndOrderSteps(request.steps());
        String normalizedPrefix =
                (request.batesPrefix() == null || request.batesPrefix().isBlank())
                        ? "BATES"
                        : request.batesPrefix().trim();
        long batesStart = request.batesStart() <= 0L ? 1L : request.batesStart();
        int batesDigits = request.batesDigits() <= 0 ? 5 : request.batesDigits();
        String watermarkText =
                request.watermarkText() == null ? "" : request.watermarkText().trim();

        String payloadSha256 =
                computePayloadSha256(
                        request.documentsBase64(),
                        watermarkText,
                        normalizedPrefix,
                        batesStart,
                        batesDigits,
                        orderedSteps);

        Optional<BatchJobRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(tenantId, request.idempotencyKey().trim());
        if (existingOpt.isPresent()) {
            BatchJobRecord existing = existingOpt.get();
            if (constantTimeEqualsHex(existing.payloadSha256(), payloadSha256)) {
                return new BatchJobExecutionResult(
                        existing, true, repository.findAuditEntries(existing.id()), EVENT_TYPE_V1);
            }
            throw new ConflictException(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency key '"
                            + request.idempotencyKey().trim()
                            + "' already exists with a divergent payload");
        }

        boolean degraded = degradedTenants.contains(tenantId);
        byte[] outputBytes;
        int totalPages;
        String finalState;

        if (degraded) {
            totalPages = request.documentsBase64().size();
            enforceQuota(tenantId, totalPages);
            outputBytes =
                    buildDegradedFallbackBytes(
                            tenantId,
                            request.idempotencyKey().trim(),
                            normalizedPrefix,
                            batesStart,
                            totalPages,
                            orderedSteps);
            finalState = "DEGRADED_COMPLETED";
        } else {
            List<byte[]> rawDocuments = decodeDocuments(request.documentsBase64());
            MergedPdfOutput merged =
                    mergeWatermarkAndBatesStamp(
                            rawDocuments,
                            watermarkText,
                            normalizedPrefix,
                            batesStart,
                            batesDigits,
                            tenantId);
            outputBytes = merged.pdfBytes();
            totalPages = merged.totalPages();
            finalState = "COMPLETED";
        }

        long batesEnd = totalPages > 0 ? batesStart + totalPages - 1L : batesStart;
        String outputSha256 = sha256Hex(outputBytes);
        String outputHmac = hmacSha256Hex(outputBytes);
        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        Instant now = clock.instant();
        String jobId = "bjob_" + UUID.randomUUID().toString().replace("-", "");

        String detail =
                degraded
                        ? "Executed deterministic metadata-only degraded fallback"
                        : "Merged "
                                + request.documentsBase64().size()
                                + " PDFs into "
                                + totalPages
                                + " pages with Bates range "
                                + formatBatesLabel(normalizedPrefix, batesStart, batesDigits)
                                + ".."
                                + formatBatesLabel(normalizedPrefix, batesEnd, batesDigits);
        BatchAuditEntry initialAudit =
                createAuditEntry(jobId, tenantId, EVENT_TYPE_V1, actorId, detail, now);
        List<BatchAuditEntry> auditEntries = List.of(initialAudit);
        String auditChecksum = computeAuditChecksum(auditEntries);

        BatchJobRecord record =
                new BatchJobRecord(
                        jobId,
                        tenantId,
                        request.idempotencyKey().trim(),
                        payloadSha256,
                        finalState,
                        1L,
                        normalizedPrefix,
                        batesStart,
                        batesEnd,
                        totalPages,
                        outputSha256,
                        outputHmac,
                        auditChecksum,
                        degraded,
                        latencyMs,
                        watermarkText,
                        actorId,
                        now,
                        now);

        repository.saveNewJob(record, outputBytes, auditEntries);
        recordUsage(tenantId, totalPages);
        publishDomainEvent(record, "JOB_COMPLETED");

        return new BatchJobExecutionResult(record, false, auditEntries, EVENT_TYPE_V1);
    }

    public BatchJobRecord getJob(String tenantId, String jobId) {
        BatchJobRecord record =
                repository
                        .findById(jobId)
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "JOB_NOT_FOUND", "Batch job not found: " + jobId));
        if (!record.tenantId().equals(tenantId)) {
            throw new ForbiddenTenantException(
                    "CROSS_TENANT_FORBIDDEN", "Access denied to batch job owned by another tenant");
        }
        return record;
    }

    public List<BatchAuditEntry> getAuditTrail(String tenantId, String jobId) {
        getJob(tenantId, jobId);
        return repository.findAuditEntries(jobId);
    }

    public ArtifactDownload getArtifact(String tenantId, String jobId) {
        BatchJobRecord record = getJob(tenantId, jobId);
        byte[] bytes =
                repository
                        .findArtifactBytes(tenantId, jobId)
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "ARTIFACT_NOT_FOUND",
                                                "Artifact bytes not found for job: " + jobId));
        if (!verifyReceipt(bytes, record.outputSha256(), record.outputHmac())) {
            throw new ConflictException(
                    "ARTIFACT_INTEGRITY_FAILURE", "Stored batch artifact failed verification");
        }
        return new ArtifactDownload(record, bytes);
    }

    public BatchJobRecord sealJob(
            String tenantId, String actorId, String jobId, long expectedVersion, String reason) {
        validateTenantAndActor(tenantId, actorId);
        BatchJobRecord existing = getJob(tenantId, jobId);
        if (existing.version() != expectedVersion) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Expected version "
                            + expectedVersion
                            + " does not match current version "
                            + existing.version());
        }
        Instant now = clock.instant();
        String detail =
                (reason == null || reason.isBlank())
                        ? "Job sealed under optimistic lock"
                        : "Job sealed: " + reason.trim();
        BatchAuditEntry sealAudit =
                createAuditEntry(jobId, tenantId, EVENT_TYPE_V1, actorId, detail, now);
        List<BatchAuditEntry> combinedAudits = new ArrayList<>(repository.findAuditEntries(jobId));
        combinedAudits.add(sealAudit);
        String nextAuditChecksum = computeAuditChecksum(combinedAudits);

        BatchJobRecord updated =
                repository.updateStateWithOptimisticLock(
                        jobId,
                        tenantId,
                        expectedVersion,
                        "SEALED",
                        nextAuditChecksum,
                        now,
                        sealAudit);
        publishDomainEvent(updated, "JOB_SEALED");
        return updated;
    }

    public boolean deleteJob(String tenantId, String actorId, String jobId) {
        validateTenantAndActor(tenantId, actorId);
        BatchJobRecord existing = getJob(tenantId, jobId);
        boolean deleted = repository.deleteCascade(jobId, tenantId);
        if (deleted) {
            usageByTenant
                    .computeIfAbsent(tenantId, k -> new TenantUsageCounters())
                    .jobsDeleted
                    .incrementAndGet();
            publishDomainEvent(existing, "JOB_DELETED");
        }
        return deleted;
    }

    public TenantUsageSnapshot getUsageSnapshot(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        TenantUsageCounters counters =
                usageByTenant.computeIfAbsent(tenantId, k -> new TenantUsageCounters());
        return new TenantUsageSnapshot(
                tenantId,
                counters.jobsExecuted.get(),
                counters.pagesProcessed.get(),
                counters.jobsDeleted.get(),
                maxJobsQuota,
                maxPagesQuota,
                degradedTenants.contains(tenantId),
                clock.instant());
    }

    public boolean setDegradedMode(String tenantId, boolean enabled) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
        return degradedTenants.contains(tenantId);
    }

    public boolean isDegradedMode(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId);
    }

    public boolean verifyReceipt(
            byte[] outputBytes, String expectedSha256Hex, String expectedHmacHex) {
        if (outputBytes == null || expectedSha256Hex == null || expectedHmacHex == null) {
            return false;
        }
        String actualSha256 = sha256Hex(outputBytes);
        String actualHmac = hmacSha256Hex(outputBytes);
        return constantTimeEqualsHex(actualSha256, expectedSha256Hex)
                && constantTimeEqualsHex(actualHmac, expectedHmacHex);
    }

    public List<BatchStep> validateAndOrderSteps(List<BatchStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return List.of();
        }
        Map<String, BatchStep> byId = new LinkedHashMap<>();
        for (BatchStep step : steps) {
            if (step == null || step.stepId() == null || step.stepId().isBlank()) {
                throw new IllegalArgumentException("Every batch step must have a non-blank stepId");
            }
            if (step.operation() == null || step.operation().isBlank()) {
                throw new IllegalArgumentException(
                        "Batch step '" + step.stepId() + "' must specify a non-blank operation");
            }
            String id = step.stepId().trim();
            if (byId.containsKey(id)) {
                throw new IllegalArgumentException("Duplicate batch stepId: " + id);
            }
            byId.put(id, step);
        }

        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adjacency = new HashMap<>();
        for (String id : byId.keySet()) {
            inDegree.put(id, 0);
            adjacency.put(id, new ArrayList<>());
        }

        for (Map.Entry<String, BatchStep> entry : byId.entrySet()) {
            String stepId = entry.getKey();
            for (String dep : entry.getValue().dependsOn()) {
                if (dep == null || dep.isBlank()) {
                    throw new IllegalArgumentException(
                            "Blank dependency reference in step '" + stepId + "'");
                }
                String depId = dep.trim();
                if (!byId.containsKey(depId)) {
                    throw new IllegalArgumentException(
                            "Step '" + stepId + "' depends on unknown step '" + depId + "'");
                }
                if (depId.equals(stepId)) {
                    throw new IllegalArgumentException(
                            "Cyclic self-dependency detected on step '" + stepId + "'");
                }
                adjacency.get(depId).add(stepId);
                inDegree.put(stepId, inDegree.get(stepId) + 1);
            }
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.addLast(entry.getKey());
            }
        }

        List<BatchStep> ordered = new ArrayList<>(byId.size());
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            ordered.add(byId.get(current));
            for (String dependent : adjacency.get(current)) {
                int nextDegree = inDegree.get(dependent) - 1;
                inDegree.put(dependent, nextDegree);
                if (nextDegree == 0) {
                    queue.addLast(dependent);
                }
            }
        }

        if (ordered.size() != byId.size()) {
            throw new IllegalArgumentException(
                    "Cyclic dependency detected in batch pipeline step graph");
        }
        return List.copyOf(ordered);
    }

    public record ArtifactDownload(BatchJobRecord record, byte[] bytes) {}

    private record MergedPdfOutput(byte[] pdfBytes, int totalPages) {}

    private MergedPdfOutput mergeWatermarkAndBatesStamp(
            List<byte[]> rawDocuments,
            String watermarkText,
            String batesPrefix,
            long batesStart,
            int batesDigits,
            String tenantId) {
        List<PDDocument> openSources = new ArrayList<>(rawDocuments.size());
        try (PDDocument mergedDoc = new PDDocument()) {
            PDFMergerUtility merger = new PDFMergerUtility();
            int totalPages = 0;
            for (byte[] docBytes : rawDocuments) {
                PDDocument srcDoc = Loader.loadPDF(docBytes);
                openSources.add(srcDoc);
                totalPages += srcDoc.getNumberOfPages();
                enforceQuota(tenantId, totalPages);
                merger.appendDocument(mergedDoc, srcDoc);
            }

            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            String safeWatermark = sanitizePdfText(watermarkText);

            for (int i = 0; i < mergedDoc.getNumberOfPages(); i++) {
                PDPage page = mergedDoc.getPage(i);
                PDRectangle mediaBox = page.getMediaBox();
                String batesLabel =
                        sanitizePdfText(formatBatesLabel(batesPrefix, batesStart + i, batesDigits));

                try (PDPageContentStream contentStream =
                        new PDPageContentStream(
                                mergedDoc,
                                page,
                                PDPageContentStream.AppendMode.APPEND,
                                true,
                                true)) {
                    if (!safeWatermark.isEmpty()) {
                        contentStream.saveGraphicsState();
                        PDExtendedGraphicsState gs = new PDExtendedGraphicsState();
                        gs.setNonStrokingAlphaConstant(0.28f);
                        contentStream.setGraphicsStateParameters(gs);
                        contentStream.setNonStrokingColor(0.55f, 0.55f, 0.55f);
                        float fontSize = 36f;
                        float textWidth = font.getStringWidth(safeWatermark) / 1000f * fontSize;
                        float centerX = mediaBox.getWidth() / 2f;
                        float centerY = mediaBox.getHeight() / 2f;
                        contentStream.beginText();
                        contentStream.setFont(font, fontSize);
                        Matrix matrix =
                                Matrix.getRotateInstance(Math.toRadians(45), centerX, centerY);
                        contentStream.setTextMatrix(matrix);
                        contentStream.newLineAtOffset(-textWidth / 2f, -fontSize / 2f);
                        contentStream.showText(safeWatermark);
                        contentStream.endText();
                        contentStream.restoreGraphicsState();
                    }

                    contentStream.saveGraphicsState();
                    contentStream.setNonStrokingColor(0.10f, 0.10f, 0.10f);
                    float batesFontSize = 10f;
                    float batesWidth = font.getStringWidth(batesLabel) / 1000f * batesFontSize;
                    float x = Math.max(18f, mediaBox.getWidth() - batesWidth - 24f);
                    float y = 18f;
                    contentStream.beginText();
                    contentStream.setFont(font, batesFontSize);
                    contentStream.newLineAtOffset(x, y);
                    contentStream.showText(batesLabel);
                    contentStream.endText();
                    contentStream.restoreGraphicsState();
                }
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            mergedDoc.save(baos);
            return new MergedPdfOutput(baos.toByteArray(), mergedDoc.getNumberOfPages());
        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "Invalid or unreadable PDF input during batch merge: " + ex.getMessage(), ex);
        } finally {
            for (PDDocument src : openSources) {
                try {
                    src.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private byte[] buildDegradedFallbackBytes(
            String tenantId,
            String idempotencyKey,
            String batesPrefix,
            long batesStart,
            int totalPages,
            List<BatchStep> orderedSteps) {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("mode", "DEGRADED_METADATA_ONLY");
        fallback.put("tenantId", tenantId);
        fallback.put("idempotencyKey", idempotencyKey);
        fallback.put("batesPrefix", batesPrefix);
        fallback.put("batesStart", batesStart);
        fallback.put("totalPages", totalPages);
        fallback.put("stepOrder", orderedSteps.stream().map(BatchStep::stepId).toList());
        try {
            return objectMapper.writeValueAsBytes(fallback);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize degraded fallback metadata", ex);
        }
    }

    private void enforceQuota(String tenantId, int additionalPages) {
        TenantUsageCounters counters =
                usageByTenant.computeIfAbsent(tenantId, k -> new TenantUsageCounters());
        if (counters.jobsExecuted.get() + 1L > maxJobsQuota) {
            throw new QuotaExceededException(
                    "TENANT_JOB_QUOTA_EXCEEDED",
                    "Tenant job quota exceeded (" + maxJobsQuota + ")");
        }
        if (counters.pagesProcessed.get() + additionalPages > maxPagesQuota) {
            throw new QuotaExceededException(
                    "TENANT_PAGE_QUOTA_EXCEEDED",
                    "Tenant page quota exceeded (" + maxPagesQuota + ")");
        }
    }

    private void recordUsage(String tenantId, int pagesProcessed) {
        TenantUsageCounters counters =
                usageByTenant.computeIfAbsent(tenantId, k -> new TenantUsageCounters());
        counters.jobsExecuted.incrementAndGet();
        counters.pagesProcessed.addAndGet(pagesProcessed);
    }

    private void publishDomainEvent(BatchJobRecord record, String action) {
        if (eventPublisher == null) {
            return;
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventType", EVENT_TYPE_V1);
        envelope.put("action", action);
        envelope.put("jobId", record.id());
        envelope.put("tenantId", record.tenantId());
        envelope.put("state", record.state());
        envelope.put("version", record.version());
        envelope.put("outputSha256", record.outputSha256());
        envelope.put("degradedFallbackUsed", record.degradedFallbackUsed());
        envelope.put("timestamp", clock.instant().toString());
        eventPublisher.publishEvent(envelope);
    }

    private BatchAuditEntry createAuditEntry(
            String jobId,
            String tenantId,
            String eventType,
            String actorId,
            String detail,
            Instant occurredAt) {
        String auditId = "aud_" + UUID.randomUUID().toString().replace("-", "");
        String canonical =
                auditId
                        + "|"
                        + jobId
                        + "|"
                        + tenantId
                        + "|"
                        + eventType
                        + "|"
                        + actorId
                        + "|"
                        + detail
                        + "|"
                        + occurredAt.toEpochMilli();
        String entrySha256 = sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
        return new BatchAuditEntry(
                auditId, jobId, tenantId, eventType, actorId, detail, entrySha256, occurredAt);
    }

    private String computeAuditChecksum(List<BatchAuditEntry> entries) {
        StringBuilder sb = new StringBuilder();
        for (BatchAuditEntry entry : entries) {
            sb.append(entry.entrySha256()).append('\n');
        }
        return sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private String computePayloadSha256(
            List<String> documentsBase64,
            String watermarkText,
            String batesPrefix,
            long batesStart,
            int batesDigits,
            List<BatchStep> orderedSteps) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("documentsBase64", documentsBase64);
        canonical.put("watermarkText", watermarkText);
        canonical.put("batesPrefix", batesPrefix);
        canonical.put("batesStart", batesStart);
        canonical.put("batesDigits", batesDigits);
        canonical.put("steps", orderedSteps);
        try {
            return sha256Hex(objectMapper.writeValueAsBytes(canonical));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize canonical payload", ex);
        }
    }

    private static List<byte[]> decodeDocuments(List<String> documentsBase64) {
        List<byte[]> decoded = new ArrayList<>(documentsBase64.size());
        for (int i = 0; i < documentsBase64.size(); i++) {
            String b64 = documentsBase64.get(i);
            if (b64 == null || b64.isBlank()) {
                throw new IllegalArgumentException("Document at index " + i + " is blank");
            }
            try {
                byte[] bytes = Base64.getDecoder().decode(b64.trim());
                if (bytes.length == 0) {
                    throw new IllegalArgumentException("Document at index " + i + " is empty");
                }
                decoded.add(bytes);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "Invalid Base64 document payload at index " + i, ex);
            }
        }
        return decoded;
    }

    private static void validateTenantAndActor(String tenantId, String actorId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (actorId == null || actorId.isBlank()) {
            throw new IllegalArgumentException("actorId must not be blank");
        }
    }

    private static void validateJobRequest(BatchJobRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Batch job request body must not be null");
        }
        if (request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (request.documentsBase64() == null || request.documentsBase64().isEmpty()) {
            throw new IllegalArgumentException("documentsBase64 must contain at least one PDF");
        }
        if (request.batesStart() < 0L) {
            throw new IllegalArgumentException("batesStart must be non-negative");
        }
        if (request.batesDigits() < 0 || request.batesDigits() > 12) {
            throw new IllegalArgumentException("batesDigits must be between 0 and 12");
        }
    }

    private static String formatBatesLabel(String prefix, long number, int digits) {
        return prefix + "-" + String.format(Locale.ROOT, "%0" + digits + "d", number);
    }

    private static String sanitizePdfText(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 32 && c <= 126) {
                sb.append(c);
            } else {
                sb.append(' ');
            }
        }
        return sb.toString().trim();
    }

    public static String sha256Hex(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(input));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public String hmacSha256Hex(byte[] input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            return toHex(mac.doFinal(input));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    public static boolean constantTimeEqualsHex(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    private static byte[] resolveSecretKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }
}
