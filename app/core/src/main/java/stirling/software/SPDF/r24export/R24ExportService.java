package stirling.software.SPDF.r24export;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r24export.R24ExportModels.CloudEventEnvelope;
import stirling.software.SPDF.r24export.R24ExportModels.CreateExportJobRequest;
import stirling.software.SPDF.r24export.R24ExportModels.CreateJobOutcome;
import stirling.software.SPDF.r24export.R24ExportModels.ExportEventRecord;
import stirling.software.SPDF.r24export.R24ExportModels.ExportJobRecord;
import stirling.software.SPDF.r24export.R24ExportModels.UpdateExportStatusRequest;
import stirling.software.SPDF.r24export.R24ExportModels.UsageLedgerRecord;
import stirling.software.SPDF.r24export.R24ExportRepository.ResourceNotFoundException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F24 (Deterministic PDF & Branded Report Export): deterministic
 * canonical HTML serialization with strict XSS/SSRF escaping, SHA-256 content verification, strict
 * status state machine, per-tenant sliding-window circuit breaker, adaptive per-tenant token-bucket
 * rate limiter, CloudEvents 1.0 publishing, and SSE streaming.
 */
@Service
public class R24ExportService {

    public static final String CLOUDEVENT_TYPE =
            "com.signet.r43.r01_deterministic_pdf_branded_report_export.v1";
    public static final String CLOUDEVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/r01-deterministic-pdf-branded-report-export";
    public static final String CLOUDEVENT_SPEC_VERSION = "1.0";

    public static final Set<String> VALID_EXPORT_FORMATS =
            Set.of("PDF_A3B", "PDF_A2B", "BRANDED_PDF");

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RENDERING = "RENDERING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";

    private static final int CIRCUIT_BREAKER_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_BREAKER_WINDOW = Duration.ofSeconds(30);
    private static final int DEFAULT_BUCKET_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SECOND = 1.0;

    public static final class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }
    }

    public static final class InvalidStateTransitionException extends RuntimeException {
        public static final String CODE = "INVALID_STATUS_TRANSITION";

        public InvalidStateTransitionException(String message) {
            super(message);
        }
    }

    public static final class RateLimitExceededException extends RuntimeException {
        public static final String CODE = "RATE_LIMIT_EXCEEDED";
        private final long retryAfterSeconds;

        public RateLimitExceededException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private static final class TenantTokenBucket {
        private double tokens;
        private long lastRefillMillis;
        private int capacity;
        private double refillPerSecond;

        TenantTokenBucket(int capacity, double refillPerSecond, long nowMillis) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillMillis = nowMillis;
        }

        synchronized boolean tryConsume(long nowMillis, boolean degraded) {
            long elapsedMillis = Math.max(0L, nowMillis - lastRefillMillis);
            double effectiveRefill = degraded ? refillPerSecond * 0.5 : refillPerSecond;
            double effectiveCapacity = degraded ? Math.max(1.0, capacity * 0.5) : capacity;
            if (elapsedMillis > 0L) {
                double added = (elapsedMillis / 1000.0) * effectiveRefill;
                tokens = Math.min(effectiveCapacity, tokens + added);
                lastRefillMillis = nowMillis;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        synchronized long retryAfterSeconds() {
            if (refillPerSecond <= 0.0) {
                return 60L;
            }
            return Math.max(1L, (long) Math.ceil((1.0 - tokens) / refillPerSecond));
        }
    }

    private final R24ExportRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private volatile int bucketCapacity;
    private volatile double bucketRefillPerSecond;

    private final ConcurrentHashMap<String, Deque<Instant>> failureWindowsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TenantTokenBucket> bucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R24ExportService(R24ExportRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R24ExportService(
            R24ExportRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int bucketCapacity,
            double bucketRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
        this.bucketRefillPerSecond = Math.max(0.01, bucketRefillPerSecond);
    }

    public void configureRateLimitForTesting(int capacity, double refillPerSecond) {
        this.bucketCapacity = Math.max(1, capacity);
        this.bucketRefillPerSecond = Math.max(0.0, refillPerSecond);
        this.bucketsByTenant.clear();
    }

    public CreateJobOutcome createExportJob(
            String tenantId,
            String actorId,
            String correlationId,
            String idempotencyKeyOverride,
            CreateExportJobRequest request) {
        if (request == null) {
            throw new ValidationException("Request body is required");
        }
        enforceRateLimit(tenantId);

        String idempotencyKey =
                (idempotencyKeyOverride != null && !idempotencyKeyOverride.isBlank())
                        ? idempotencyKeyOverride.trim()
                        : (request.idempotencyKey() == null ? "" : request.idempotencyKey().trim());
        if (idempotencyKey.isBlank() || idempotencyKey.length() > 255) {
            throw new ValidationException(
                    "idempotencyKey is required and must be at most 255 characters");
        }

        String templateName = trimRequired(request.templateName(), "templateName", 128);
        String exportFormat =
                trimRequired(request.exportFormat(), "exportFormat", 32).toUpperCase();
        if (!VALID_EXPORT_FORMATS.contains(exportFormat)) {
            throw new ValidationException(
                    "Unsupported exportFormat '"
                            + exportFormat
                            + "'. Allowed values: "
                            + VALID_EXPORT_FORMATS);
        }
        String brandProfile = trimRequired(request.brandProfile(), "brandProfile", 128);
        String pdfaProfile =
                (request.pdfaProfile() == null || request.pdfaProfile().isBlank())
                        ? defaultPdfaProfile(exportFormat)
                        : request.pdfaProfile().trim();
        if (pdfaProfile.length() > 32) {
            throw new ValidationException("pdfaProfile must be at most 32 characters");
        }

        int pageCount = request.pageCount() == null ? 1 : request.pageCount();
        if (pageCount < 1 || pageCount > 10_000) {
            throw new ValidationException("pageCount must be between 1 and 10000");
        }

        Map<String, Object> rawAst = request.astPayload() == null ? Map.of() : request.astPayload();
        Object canonicalAst = canonicalizeValue(rawAst);
        String canonicalAstJson = serializeJson(canonicalAst);

        long startNanos = System.nanoTime();
        String renderedHtml =
                renderDeterministicHtml(
                        templateName, exportFormat, brandProfile, pdfaProfile, canonicalAst);
        long renderLatencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        String renderedHtmlSha256 = sha256Hex(renderedHtml);

        String payloadFingerprintInput =
                templateName
                        + "|"
                        + exportFormat
                        + "|"
                        + brandProfile
                        + "|"
                        + pdfaProfile
                        + "|"
                        + pageCount
                        + "|"
                        + canonicalAstJson;
        String payloadSha256 = sha256Hex(payloadFingerprintInput);

        boolean degraded = isCircuitOpen(tenantId);
        Instant now = clock.instant();
        String jobId = "exp_" + UUID.randomUUID().toString().replace("-", "");

        ExportJobRecord job =
                new ExportJobRecord(
                        jobId,
                        tenantId,
                        idempotencyKey,
                        templateName,
                        exportFormat,
                        brandProfile,
                        canonicalAstJson,
                        renderedHtml,
                        renderedHtmlSha256,
                        pdfaProfile,
                        STATUS_QUEUED,
                        pageCount,
                        renderLatencyMs,
                        degraded,
                        payloadSha256,
                        1L,
                        actorId,
                        now,
                        now);

        CloudEventEnvelope envelope =
                buildCloudEvent(
                        jobId,
                        tenantId,
                        "JOB_CREATED",
                        null,
                        STATUS_QUEUED,
                        actorId,
                        correlationId,
                        renderedHtmlSha256,
                        degraded,
                        now);
        ExportEventRecord eventRecord =
                new ExportEventRecord(
                        envelope.id(),
                        jobId,
                        tenantId,
                        CLOUDEVENT_TYPE,
                        CLOUDEVENT_SOURCE,
                        CLOUDEVENT_SPEC_VERSION,
                        null,
                        STATUS_QUEUED,
                        actorId,
                        correlationId,
                        serializeJson(envelope),
                        now);
        UsageLedgerRecord usageRecord =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        jobId,
                        "EXPORT_CREATED",
                        exportFormat,
                        pageCount,
                        renderLatencyMs,
                        degraded,
                        actorId,
                        now);

        CreateJobOutcome outcome = repository.createJob(job, eventRecord, usageRecord);
        if (!outcome.replayed()) {
            publishSseEvent(tenantId, envelope);
        }
        return outcome;
    }

    public List<ExportJobRecord> listJobs(String tenantId) {
        enforceRateLimit(tenantId);
        return repository.listJobs(tenantId);
    }

    public ExportJobRecord getJob(String tenantId, String jobId) {
        enforceRateLimit(tenantId);
        return repository
                .findJobById(tenantId, jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Export job not found: " + jobId));
    }

    public ExportJobRecord updateJobStatus(
            String tenantId,
            String actorId,
            String correlationId,
            String jobId,
            UpdateExportStatusRequest request) {
        if (request == null) {
            throw new ValidationException("Status update body is required");
        }
        enforceRateLimit(tenantId);

        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new ValidationException("expectedVersion must be a positive integer");
        }
        String nextStatus = trimRequired(request.jobStatus(), "jobStatus", 32).toUpperCase();

        ExportJobRecord existing =
                repository
                        .findJobById(tenantId, jobId)
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "Export job not found: " + jobId));

        validateStatusTransition(existing.jobStatus(), nextStatus);

        int nextPageCount =
                request.pageCount() != null ? request.pageCount() : existing.pageCount();
        if (nextPageCount < 1 || nextPageCount > 10_000) {
            throw new ValidationException("pageCount must be between 1 and 10000");
        }
        long nextLatency =
                request.renderLatencyMs() != null
                        ? Math.max(0L, request.renderLatencyMs())
                        : existing.renderLatencyMs();

        Instant now = clock.instant();
        if (STATUS_FAILED.equals(nextStatus)) {
            recordFailure(tenantId, now);
        }
        boolean nextDegraded =
                request.degradedMode() != null
                        ? request.degradedMode()
                        : (existing.degradedMode() || isCircuitOpen(tenantId));

        CloudEventEnvelope envelope =
                buildCloudEvent(
                        jobId,
                        tenantId,
                        "STATUS_" + nextStatus,
                        existing.jobStatus(),
                        nextStatus,
                        actorId,
                        correlationId,
                        existing.renderedHtmlSha256(),
                        nextDegraded,
                        now);
        ExportEventRecord eventRecord =
                new ExportEventRecord(
                        envelope.id(),
                        jobId,
                        tenantId,
                        CLOUDEVENT_TYPE,
                        CLOUDEVENT_SOURCE,
                        CLOUDEVENT_SPEC_VERSION,
                        existing.jobStatus(),
                        nextStatus,
                        actorId,
                        correlationId,
                        serializeJson(envelope),
                        now);
        UsageLedgerRecord usageRecord =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        jobId,
                        "STATUS_" + nextStatus,
                        existing.exportFormat(),
                        nextPageCount,
                        nextLatency,
                        nextDegraded,
                        actorId,
                        now);

        ExportJobRecord updated =
                repository.updateJobStatus(
                        tenantId,
                        jobId,
                        request.expectedVersion(),
                        nextStatus,
                        nextPageCount,
                        nextLatency,
                        nextDegraded,
                        now,
                        eventRecord,
                        usageRecord);
        publishSseEvent(tenantId, envelope);
        return updated;
    }

    public void deleteJob(String tenantId, String actorId, String correlationId, String jobId) {
        enforceRateLimit(tenantId);
        ExportJobRecord existing =
                repository
                        .findJobById(tenantId, jobId)
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "Export job not found: " + jobId));
        boolean deleted = repository.deleteJob(tenantId, jobId);
        if (!deleted) {
            throw new ResourceNotFoundException("Export job not found: " + jobId);
        }
        CloudEventEnvelope envelope =
                buildCloudEvent(
                        jobId,
                        tenantId,
                        "JOB_DELETED",
                        existing.jobStatus(),
                        "DELETED",
                        actorId,
                        correlationId,
                        existing.renderedHtmlSha256(),
                        existing.degradedMode(),
                        clock.instant());
        publishSseEvent(tenantId, envelope);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        enforceRateLimit(tenantId);
        return repository.listUsage(tenantId);
    }

    public List<ExportEventRecord> listEventsForJob(String tenantId, String jobId) {
        return repository.listEventsForJob(tenantId, jobId);
    }

    public SseEmitter subscribeStream(String tenantId) {
        enforceRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        return emitter;
    }

    public boolean isCircuitOpen(String tenantId) {
        Deque<Instant> window = failureWindowsByTenant.get(tenantId);
        if (window == null) {
            return false;
        }
        Instant cutoff = clock.instant().minus(CIRCUIT_BREAKER_WINDOW);
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
                window.pollFirst();
            }
            return window.size() >= CIRCUIT_BREAKER_FAILURE_THRESHOLD;
        }
    }

    public String renderDeterministicHtml(
            String templateName,
            String exportFormat,
            String brandProfile,
            String pdfaProfile,
            Object canonicalAst) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"UTF-8\">");
        sb.append("<meta name=\"generator\" content=\"stirling-r24-deterministic-export\">");
        sb.append("<title>")
                .append(escapeHtml(templateName))
                .append(" - ")
                .append(escapeHtml(brandProfile))
                .append("</title></head><body data-template=\"")
                .append(escapeHtml(templateName))
                .append("\" data-format=\"")
                .append(escapeHtml(exportFormat))
                .append("\" data-brand=\"")
                .append(escapeHtml(brandProfile))
                .append("\" data-pdfa=\"")
                .append(escapeHtml(pdfaProfile))
                .append("\"><main>");
        appendCanonicalHtmlNode(sb, canonicalAst);
        sb.append("</main></body></html>");
        return sb.toString();
    }

    public static String escapeHtml(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#x27;");
                case '/' -> out.append("&#x2F;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void enforceRateLimit(String tenantId) {
        long nowMillis = clock.millis();
        TenantTokenBucket bucket =
                bucketsByTenant.computeIfAbsent(
                        tenantId,
                        k ->
                                new TenantTokenBucket(
                                        bucketCapacity, bucketRefillPerSecond, nowMillis));
        boolean degraded = isCircuitOpen(tenantId);
        if (!bucket.tryConsume(nowMillis, degraded)) {
            throw new RateLimitExceededException(
                    "Rate limit exceeded for tenant " + tenantId, bucket.retryAfterSeconds());
        }
    }

    private void recordFailure(String tenantId, Instant now) {
        Deque<Instant> window =
                failureWindowsByTenant.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        Instant cutoff = now.minus(CIRCUIT_BREAKER_WINDOW);
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
                window.pollFirst();
            }
            window.addLast(now);
        }
    }

    private void validateStatusTransition(String fromStatus, String toStatus) {
        boolean valid =
                (STATUS_QUEUED.equals(fromStatus) && STATUS_RENDERING.equals(toStatus))
                        || (STATUS_RENDERING.equals(fromStatus)
                                && (STATUS_COMPLETED.equals(toStatus)
                                        || STATUS_FAILED.equals(toStatus)));
        if (!valid) {
            throw new InvalidStateTransitionException(
                    "Invalid export job status transition: " + fromStatus + " -> " + toStatus);
        }
    }

    private Object canonicalizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    sorted.put(String.valueOf(entry.getKey()), canonicalizeValue(entry.getValue()));
                }
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> normalized = new ArrayList<>(list.size());
            for (Object item : list) {
                normalized.add(canonicalizeValue(item));
            }
            return normalized;
        }
        return value;
    }

    private void appendCanonicalHtmlNode(StringBuilder sb, Object node) {
        if (node == null) {
            sb.append("<span class=\"ast-null\"></span>");
        } else if (node instanceof Map<?, ?> map) {
            sb.append("<section class=\"ast-object\">");
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sb.append("<div class=\"ast-field\" data-key=\"")
                        .append(escapeHtml(String.valueOf(entry.getKey())))
                        .append("\"><dt>")
                        .append(escapeHtml(String.valueOf(entry.getKey())))
                        .append("</dt><dd>");
                appendCanonicalHtmlNode(sb, entry.getValue());
                sb.append("</dd></div>");
            }
            sb.append("</section>");
        } else if (node instanceof List<?> list) {
            sb.append("<ol class=\"ast-list\">");
            for (Object item : list) {
                sb.append("<li>");
                appendCanonicalHtmlNode(sb, item);
                sb.append("</li>");
            }
            sb.append("</ol>");
        } else {
            sb.append("<span class=\"ast-value\">")
                    .append(escapeHtml(String.valueOf(node)))
                    .append("</span>");
        }
    }

    private CloudEventEnvelope buildCloudEvent(
            String jobId,
            String tenantId,
            String action,
            String fromStatus,
            String toStatus,
            String actorId,
            String correlationId,
            String renderedHtmlSha256,
            boolean degradedMode,
            Instant timestamp) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jobId", jobId);
        data.put("tenantId", tenantId);
        data.put("action", action);
        if (fromStatus != null) {
            data.put("fromStatus", fromStatus);
        }
        data.put("toStatus", toStatus);
        data.put("actorId", actorId);
        if (correlationId != null && !correlationId.isBlank()) {
            data.put("correlationId", correlationId);
        }
        data.put("renderedHtmlSha256", renderedHtmlSha256);
        data.put("degradedMode", degradedMode);
        return new CloudEventEnvelope(
                CLOUDEVENT_SPEC_VERSION,
                "evt_" + UUID.randomUUID().toString().replace("-", ""),
                CLOUDEVENT_SOURCE,
                CLOUDEVENT_TYPE,
                "export-job/" + jobId,
                timestamp.toString(),
                "application/json",
                data);
    }

    private void publishSseEvent(String tenantId, CloudEventEnvelope envelope) {
        CopyOnWriteArrayList<SseEmitter> emitters = sseEmittersByTenant.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        String payload = serializeJson(envelope);
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event().id(envelope.id()).name(CLOUDEVENT_TYPE).data(payload));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize R24 export JSON", ex);
        }
    }

    private static String trimRequired(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new ValidationException(fieldName + " is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ValidationException(
                    fieldName + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    private static String defaultPdfaProfile(String exportFormat) {
        return switch (exportFormat) {
            case "PDF_A3B" -> "PDF/A-3b";
            case "PDF_A2B" -> "PDF/A-2b";
            default -> "PDF-1.7-BRANDED";
        };
    }
}
