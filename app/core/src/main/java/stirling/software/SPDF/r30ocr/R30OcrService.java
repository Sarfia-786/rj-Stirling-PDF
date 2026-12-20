package stirling.software.SPDF.r30ocr;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r30ocr.R30OcrModels.CloudEventEnvelope;
import stirling.software.SPDF.r30ocr.R30OcrModels.CreateOcrJobRequest;
import stirling.software.SPDF.r30ocr.R30OcrModels.CreateOcrOutcome;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrChunkRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrJobRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.R30OcrException;
import stirling.software.SPDF.r30ocr.R30OcrModels.UpdateOcrJobRequest;
import stirling.software.SPDF.r30ocr.R30OcrModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for R43-F30 (R34 Neural OCR &amp; R43 Attachment Ingestion): MIME allowlist, size
 * limits, path-traversal sanitization, SHA-256 digests, OCR text chunking, quarantine detection,
 * per-tenant adaptive token-bucket rate limiting, CloudEvents 1.0 publishing, and SSE fan-out.
 */
@Service
public class R30OcrService {

    public static final long MAX_ATTACHMENT_BYTES = 26_214_400L; // 25 MB
    public static final int DEFAULT_MAX_CHUNK_CHARS = 240;
    public static final int MIN_CHUNK_CHARS = 32;
    public static final int MAX_CHUNK_CHARS = 4096;

    public static final String CLOUD_EVENT_SPEC_VERSION = "1.0";
    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.r34_neural_ocr_r43_attachment_ingestion.v1";
    public static final String CLOUD_EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/r34-neural-ocr-r43-attachment-ingestion";

    public static final Set<String> ALLOWED_MIME_TYPES =
            Set.of("application/pdf", "image/png", "image/jpeg", "image/tiff", "text/plain");

    private static final Set<String> SUSPICIOUS_EXTENSIONS =
            Set.of(
                    ".exe", ".bat", ".cmd", ".sh", ".ps1", ".js", ".msi", ".dll", ".scr", ".vbs",
                    ".jar", ".com", ".pif", ".hta");

    private static final Set<String> ALLOWED_STATUSES =
            Set.of("QUEUED", "PROCESSING", "COMPLETED", "QUARANTINED", "FAILED", "ARCHIVED");

    private static final Pattern SAFE_LANGUAGE_PATTERN =
            Pattern.compile("^[a-zA-Z]{2,8}(-[a-zA-Z0-9]{2,8})?$");

    private static final double DEFAULT_BUCKET_CAPACITY = 60.0;
    private static final double DEFAULT_REFILL_PER_SECOND = 15.0;

    private final R30OcrRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final double bucketCapacity;
    private final double refillPerSecond;

    private final ConcurrentHashMap<String, AdaptiveTokenBucket> rateLimiters =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmitters =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<CloudEventEnvelope> recentEvents =
            new CopyOnWriteArrayList<>();

    @Autowired
    public R30OcrService(R30OcrRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R30OcrService(
            R30OcrRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            double bucketCapacity,
            double refillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1.0, bucketCapacity);
        this.refillPerSecond = Math.max(0.0, refillPerSecond);
    }

    public CreateOcrOutcome createJob(
            String tenantId, String actorId, String idempotencyKey, CreateOcrJobRequest request) {
        enforceRateLimit(tenantId);
        if (request == null) {
            throw new R30OcrException(400, "INVALID_REQUEST", "Request body must not be null");
        }

        String sanitizedFilename = validateAndSanitizeFilename(request.filename());
        String normalizedMime = validateMimeType(request.mimeType());
        String languageCode = normalizeLanguageCode(request.languageCode());
        int maxChunkChars = normalizeMaxChunkChars(request.maxChunkChars());

        byte[] decodedPayload = decodeBase64IfPresent(request.contentBase64());
        long effectiveSize =
                resolveAndValidateSize(request.sizeBytes(), decodedPayload, request.rawText());

        byte[] digestInput =
                decodedPayload != null
                        ? decodedPayload
                        : buildFallbackDigestBytes(
                                sanitizedFilename,
                                normalizedMime,
                                effectiveSize,
                                request.rawText());
        String attachmentSha256 = sha256Hex(digestInput);

        boolean quarantined =
                isSuspiciousAttachment(sanitizedFilename, decodedPayload, request.rawText());
        String extractedText =
                quarantined
                        ? ""
                        : extractNormalizedText(
                                sanitizedFilename,
                                normalizedMime,
                                decodedPayload,
                                request.rawText());
        double confidenceScore =
                quarantined ? 0.0 : computeConfidenceScore(normalizedMime, extractedText);
        String status = quarantined ? "QUARANTINED" : "COMPLETED";

        String resolvedIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? UUID.randomUUID().toString()
                        : idempotencyKey.trim();
        if (resolvedIdemKey.length() > 128) {
            throw new R30OcrException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters");
        }

        String payloadSha256 =
                computeRequestPayloadSha256(
                        sanitizedFilename,
                        normalizedMime,
                        effectiveSize,
                        languageCode,
                        attachmentSha256,
                        request.rawText(),
                        maxChunkChars);

        Instant now = clock.instant();
        String jobId = "ocr_" + UUID.randomUUID().toString().replace("-", "");
        List<OcrChunkRecord> chunks =
                quarantined
                        ? List.of()
                        : chunkExtractedText(jobId, tenantId, extractedText, maxChunkChars, now);

        OcrJobRecord job =
                new OcrJobRecord(
                        jobId,
                        tenantId,
                        resolvedIdemKey,
                        sanitizedFilename,
                        normalizedMime,
                        effectiveSize,
                        languageCode,
                        extractedText,
                        confidenceScore,
                        attachmentSha256,
                        quarantined,
                        status,
                        payloadSha256,
                        1L,
                        actorId,
                        now,
                        now,
                        chunks);

        UsageLedgerRecord usageEntry =
                new UsageLedgerRecord(
                        UUID.randomUUID().toString(),
                        tenantId,
                        jobId,
                        "CREATE",
                        normalizedMime,
                        effectiveSize,
                        chunks.size(),
                        quarantined,
                        actorId,
                        now);

        CreateOcrOutcome outcome = repository.createIdempotent(job, usageEntry);
        if (!outcome.replayed()) {
            if (quarantined) {
                AdaptiveTokenBucket bucket = rateLimiters.get(tenantId);
                if (bucket != null) {
                    bucket.applyQuarantinePenalty();
                }
            }
            publishCloudEvent(
                    tenantId,
                    outcome.job().id(),
                    quarantined ? "job.quarantined" : "job.created",
                    outcome.job());
        }
        return outcome;
    }

    public List<OcrJobRecord> listJobs(String tenantId, int limit) {
        enforceRateLimit(tenantId);
        return repository.listByTenant(tenantId, limit);
    }

    public OcrJobRecord getJob(String tenantId, String jobId) {
        enforceRateLimit(tenantId);
        return repository
                .findById(tenantId, jobId)
                .orElseThrow(
                        () ->
                                new R30OcrException(
                                        404,
                                        R30OcrRepository.CODE_NOT_FOUND,
                                        "OCR attachment job not found"));
    }

    public OcrJobRecord updateJob(
            String tenantId, String actorId, String jobId, UpdateOcrJobRequest request) {
        enforceRateLimit(tenantId);
        if (request == null
                || request.expectedVersion() == null
                || request.expectedVersion() < 1L) {
            throw new R30OcrException(
                    400,
                    "INVALID_VERSION",
                    "expectedVersion is required and must be a positive integer");
        }

        OcrJobRecord current =
                repository
                        .findById(tenantId, jobId)
                        .orElseThrow(
                                () ->
                                        new R30OcrException(
                                                404,
                                                R30OcrRepository.CODE_NOT_FOUND,
                                                "OCR attachment job not found"));

        boolean nextQuarantined =
                request.quarantined() != null ? request.quarantined() : current.quarantined();
        String nextStatus =
                request.status() != null && !request.status().isBlank()
                        ? normalizeStatus(request.status())
                        : (nextQuarantined ? "QUARANTINED" : current.status());
        String nextLanguage =
                request.languageCode() != null && !request.languageCode().isBlank()
                        ? normalizeLanguageCode(request.languageCode())
                        : current.languageCode();

        String nextText;
        List<OcrChunkRecord> replacementChunks = null;
        Instant now = clock.instant();
        if (nextQuarantined) {
            nextText = "";
            replacementChunks = List.of();
        } else if (request.extractedText() != null) {
            nextText = request.extractedText().trim();
            replacementChunks =
                    chunkExtractedText(jobId, tenantId, nextText, DEFAULT_MAX_CHUNK_CHARS, now);
        } else {
            nextText = current.extractedText();
        }

        OcrJobRecord updated =
                repository.updateOptimistic(
                        tenantId,
                        jobId,
                        request.expectedVersion(),
                        nextStatus,
                        nextLanguage,
                        nextText,
                        nextQuarantined,
                        replacementChunks,
                        actorId,
                        now);

        publishCloudEvent(tenantId, updated.id(), "job.updated", updated);
        return updated;
    }

    public void deleteJob(String tenantId, String actorId, String jobId) {
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(tenantId, jobId, actorId, clock.instant());
        if (!deleted) {
            throw new R30OcrException(
                    404, R30OcrRepository.CODE_NOT_FOUND, "OCR attachment job not found");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "job.deleted");
        payload.put("jobId", jobId);
        payload.put("tenantId", tenantId);
        payload.put("actorId", actorId);
        broadcastEvent(tenantId, jobId, payload);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, int limit) {
        enforceRateLimit(tenantId);
        return repository.listUsageByTenant(tenantId, limit);
    }

    public List<OcrChunkRecord> findChunks(String tenantId, String jobId) {
        return repository.findChunksByJobId(tenantId, jobId);
    }

    public SseEmitter subscribe(String tenantId) {
        enforceRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(300_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("event", "stream.connected");
        hello.put("tenantId", tenantId);
        CloudEventEnvelope envelope = buildCloudEvent(tenantId, "stream", hello);
        sendToEmitter(list, emitter, envelope);
        return emitter;
    }

    public List<CloudEventEnvelope> getRecentEventsForTenant(String tenantId) {
        String prefix = "tenant/" + tenantId + "/";
        return recentEvents.stream()
                .filter(e -> e.subject() != null && e.subject().startsWith(prefix))
                .toList();
    }

    // --- Validation, digest, quarantine, chunking ---

    public static String validateAndSanitizeFilename(String rawFilename) {
        if (rawFilename == null || rawFilename.isBlank()) {
            throw new R30OcrException(400, "INVALID_FILENAME", "Filename is required");
        }
        String trimmed = rawFilename.trim();
        if (trimmed.length() > 255) {
            throw new R30OcrException(
                    400, "INVALID_FILENAME", "Filename must be at most 255 characters");
        }
        if (trimmed.contains("..")
                || trimmed.contains("/")
                || trimmed.contains("\\")
                || trimmed.indexOf('\0') >= 0) {
            throw new R30OcrException(
                    400,
                    "INVALID_FILENAME",
                    "Filename must not contain path traversal or directory separator characters");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new R30OcrException(
                        400, "INVALID_FILENAME", "Filename must not contain control characters");
            }
        }
        return trimmed;
    }

    public static String validateMimeType(String rawMimeType) {
        if (rawMimeType == null || rawMimeType.isBlank()) {
            throw new R30OcrException(400, "UNSUPPORTED_MIME_TYPE", "MIME type is required");
        }
        String normalized = rawMimeType.trim().toLowerCase(Locale.ROOT);
        int semicolon = normalized.indexOf(';');
        if (semicolon >= 0) {
            normalized = normalized.substring(0, semicolon).trim();
        }
        if (!ALLOWED_MIME_TYPES.contains(normalized)) {
            throw new R30OcrException(
                    400,
                    "UNSUPPORTED_MIME_TYPE",
                    "Unsupported MIME type '" + normalized + "'. Allowed: " + ALLOWED_MIME_TYPES);
        }
        return normalized;
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data == null ? new byte[0] : data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static byte[] decodeBase64IfPresent(String contentBase64) {
        if (contentBase64 == null || contentBase64.isBlank()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(contentBase64.trim());
        } catch (IllegalArgumentException ex) {
            throw new R30OcrException(
                    400, "INVALID_BASE64", "contentBase64 is not valid Base64 data");
        }
    }

    private static long resolveAndValidateSize(
            Long declaredSize, byte[] decodedPayload, String rawText) {
        long actualSize;
        if (decodedPayload != null) {
            actualSize = decodedPayload.length;
        } else if (declaredSize != null) {
            actualSize = declaredSize;
        } else if (rawText != null) {
            actualSize = rawText.getBytes(StandardCharsets.UTF_8).length;
        } else {
            actualSize = 0L;
        }

        if (declaredSize != null && declaredSize > MAX_ATTACHMENT_BYTES) {
            throw new R30OcrException(
                    400,
                    "ATTACHMENT_TOO_LARGE",
                    "Attachment size exceeds maximum allowed 25 MB (26214400 bytes)");
        }
        if (actualSize > MAX_ATTACHMENT_BYTES) {
            throw new R30OcrException(
                    400,
                    "ATTACHMENT_TOO_LARGE",
                    "Attachment payload exceeds maximum allowed 25 MB (26214400 bytes)");
        }
        if (actualSize < 0L
                || (declaredSize != null && declaredSize <= 0L && decodedPayload == null)) {
            throw new R30OcrException(
                    400, "INVALID_SIZE", "Attachment sizeBytes must be a positive integer");
        }
        return Math.max(actualSize, declaredSize == null ? actualSize : declaredSize);
    }

    private static String normalizeLanguageCode(String rawLang) {
        if (rawLang == null || rawLang.isBlank()) {
            return "eng";
        }
        String trimmed = rawLang.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_LANGUAGE_PATTERN.matcher(trimmed).matches()) {
            throw new R30OcrException(
                    400, "INVALID_LANGUAGE_CODE", "Invalid OCR language code: " + rawLang);
        }
        return trimmed;
    }

    private static int normalizeMaxChunkChars(Integer requested) {
        if (requested == null) {
            return DEFAULT_MAX_CHUNK_CHARS;
        }
        if (requested < MIN_CHUNK_CHARS || requested > MAX_CHUNK_CHARS) {
            throw new R30OcrException(
                    400,
                    "INVALID_CHUNK_SIZE",
                    "maxChunkChars must be between " + MIN_CHUNK_CHARS + " and " + MAX_CHUNK_CHARS);
        }
        return requested;
    }

    private static String normalizeStatus(String rawStatus) {
        String upper = rawStatus.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_STATUSES.contains(upper)) {
            throw new R30OcrException(
                    400, "INVALID_STATUS", "Unsupported OCR job status: " + rawStatus);
        }
        return upper;
    }

    private static boolean isSuspiciousAttachment(
            String filename, byte[] decodedPayload, String rawText) {
        String lowerName = filename.toLowerCase(Locale.ROOT);
        for (String ext : SUSPICIOUS_EXTENSIONS) {
            if (lowerName.endsWith(ext)) {
                return true;
            }
        }
        if (decodedPayload != null && decodedPayload.length >= 2) {
            // PE executable ('MZ')
            if (decodedPayload[0] == 'M' && decodedPayload[1] == 'Z') {
                return true;
            }
            // ELF binary (0x7F 'E' 'L' 'F')
            if (decodedPayload.length >= 4
                    && decodedPayload[0] == 0x7F
                    && decodedPayload[1] == 'E'
                    && decodedPayload[2] == 'L'
                    && decodedPayload[3] == 'F') {
                return true;
            }
            // Shell shebang ('#!')
            if (decodedPayload[0] == '#' && decodedPayload[1] == '!') {
                return true;
            }
            String snippet =
                    new String(
                                    decodedPayload,
                                    0,
                                    Math.min(decodedPayload.length, 2048),
                                    StandardCharsets.UTF_8)
                            .toLowerCase(Locale.ROOT);
            if (containsSuspiciousScriptMarker(snippet)) {
                return true;
            }
        }
        if (rawText != null && containsSuspiciousScriptMarker(rawText.toLowerCase(Locale.ROOT))) {
            return true;
        }
        return false;
    }

    private static boolean containsSuspiciousScriptMarker(String lower) {
        return lower.contains("<script")
                || lower.contains("powershell -enc")
                || lower.contains("cmd.exe /c")
                || lower.contains("javascript:");
    }

    private static String extractNormalizedText(
            String filename, String mimeType, byte[] decodedPayload, String rawText) {
        if (rawText != null && !rawText.isBlank()) {
            return rawText.trim();
        }
        if (decodedPayload != null && decodedPayload.length > 0 && "text/plain".equals(mimeType)) {
            return new String(decodedPayload, StandardCharsets.UTF_8).trim();
        }
        return "OCR extracted document [" + filename + "] (" + mimeType + ")";
    }

    private static double computeConfidenceScore(String mimeType, String extractedText) {
        if (extractedText == null || extractedText.isBlank()) {
            return 0.0;
        }
        return switch (mimeType) {
            case "text/plain" -> 0.99;
            case "application/pdf" -> 0.95;
            case "image/tiff", "image/png" -> 0.92;
            case "image/jpeg" -> 0.89;
            default -> 0.85;
        };
    }

    private static List<OcrChunkRecord> chunkExtractedText(
            String jobId, String tenantId, String text, int maxChunkChars, Instant createdAt) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<OcrChunkRecord> chunks = new ArrayList<>();
        int length = text.length();
        int offset = 0;
        int index = 0;

        while (offset < length) {
            int end = Math.min(offset + maxChunkChars, length);
            if (end < length) {
                int lastSpace = text.lastIndexOf(' ', end);
                if (lastSpace > offset + (maxChunkChars / 3)) {
                    end = lastSpace;
                }
            }
            String piece = text.substring(offset, end).trim();
            if (!piece.isEmpty()) {
                int words = piece.split("\\s+").length;
                int tokenEstimate = Math.max(words, (piece.length() + 3) / 4);
                chunks.add(
                        new OcrChunkRecord(
                                UUID.randomUUID().toString(),
                                jobId,
                                tenantId,
                                index++,
                                piece,
                                tokenEstimate,
                                offset,
                                end,
                                createdAt));
            }
            offset = end;
            while (offset < length && Character.isWhitespace(text.charAt(offset))) {
                offset++;
            }
        }
        return chunks;
    }

    private static byte[] buildFallbackDigestBytes(
            String filename, String mimeType, long sizeBytes, String rawText) {
        String canonical =
                filename
                        + "\n"
                        + mimeType
                        + "\n"
                        + sizeBytes
                        + "\n"
                        + (rawText == null ? "" : rawText);
        return canonical.getBytes(StandardCharsets.UTF_8);
    }

    private static String computeRequestPayloadSha256(
            String filename,
            String mimeType,
            long sizeBytes,
            String languageCode,
            String attachmentSha256,
            String rawText,
            int maxChunkChars) {
        String canonical =
                String.join(
                        "|",
                        filename,
                        mimeType,
                        Long.toString(sizeBytes),
                        languageCode,
                        attachmentSha256,
                        rawText == null ? "" : rawText,
                        Integer.toString(maxChunkChars));
        return sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
    }

    // --- Rate limiting & CloudEvents SSE ---

    private void enforceRateLimit(String tenantId) {
        AdaptiveTokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new AdaptiveTokenBucket(bucketCapacity, refillPerSecond, clock));
        if (!bucket.tryConsume(1.0)) {
            throw new R30OcrException(
                    429,
                    "RATE_LIMIT_EXCEEDED",
                    "Per-tenant OCR attachment rate limit exceeded; retry shortly",
                    true);
        }
    }

    private void publishCloudEvent(
            String tenantId, String jobId, String eventAction, OcrJobRecord job) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("event", eventAction);
        data.put("jobId", job.id());
        data.put("tenantId", job.tenantId());
        data.put("filename", job.filename());
        data.put("mimeType", job.mimeType());
        data.put("status", job.status());
        data.put("quarantined", job.quarantined());
        data.put("attachmentSha256", job.attachmentSha256());
        data.put("chunkCount", job.chunks().size());
        data.put("version", job.version());
        broadcastEvent(tenantId, jobId, data);
    }

    private void broadcastEvent(String tenantId, String jobId, Map<String, Object> data) {
        CloudEventEnvelope envelope = buildCloudEvent(tenantId, "ocr-job/" + jobId, data);
        recentEvents.add(envelope);
        while (recentEvents.size() > 200) {
            recentEvents.remove(0);
        }
        CopyOnWriteArrayList<SseEmitter> list = sseEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            sendToEmitter(list, emitter, envelope);
        }
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String resourceSuffix, Map<String, Object> data) {
        return new CloudEventEnvelope(
                CLOUD_EVENT_SPEC_VERSION,
                UUID.randomUUID().toString(),
                CLOUD_EVENT_SOURCE,
                CLOUD_EVENT_TYPE,
                "tenant/" + tenantId + "/" + resourceSuffix,
                clock.instant().toString(),
                "application/json",
                data);
    }

    private void sendToEmitter(
            CopyOnWriteArrayList<SseEmitter> list,
            SseEmitter emitter,
            CloudEventEnvelope envelope) {
        try {
            String json = objectMapper.writeValueAsString(envelope);
            emitter.send(SseEmitter.event().id(envelope.id()).name(CLOUD_EVENT_TYPE).data(json));
        } catch (IOException | IllegalStateException | JacksonException ex) {
            list.remove(emitter);
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {
                // Already completed
            }
        }
    }

    private static final class AdaptiveTokenBucket {
        private final double baseCapacity;
        private final double baseRefillPerSecond;
        private final Clock clock;
        private double tokens;
        private long lastRefillMillis;
        private int penaltyLevel;

        private AdaptiveTokenBucket(double capacity, double refillPerSecond, Clock clock) {
            this.baseCapacity = capacity;
            this.baseRefillPerSecond = refillPerSecond;
            this.clock = clock;
            this.tokens = capacity;
            this.lastRefillMillis = clock.millis();
            this.penaltyLevel = 0;
        }

        synchronized boolean tryConsume(double cost) {
            refill();
            if (tokens >= cost) {
                tokens -= cost;
                return true;
            }
            return false;
        }

        synchronized void applyQuarantinePenalty() {
            penaltyLevel = Math.min(penaltyLevel + 1, 3);
        }

        private void refill() {
            long now = clock.millis();
            long elapsedMs = Math.max(0L, now - lastRefillMillis);
            if (elapsedMs > 0L) {
                double effectiveRefill = baseRefillPerSecond / (1.0 + (0.25 * penaltyLevel));
                double added = (elapsedMs / 1000.0) * effectiveRefill;
                tokens = Math.min(baseCapacity, tokens + added);
                lastRefillMillis = now;
            }
        }
    }
}
