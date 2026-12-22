package stirling.software.SPDF.r50compress;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r50compress.R50CompressModels.CloudEventEnvelope;
import stirling.software.SPDF.r50compress.R50CompressModels.CodecProfile;
import stirling.software.SPDF.r50compress.R50CompressModels.CompressionJobRecord;
import stirling.software.SPDF.r50compress.R50CompressModels.CreateCompressionJobRequest;
import stirling.software.SPDF.r50compress.R50CompressModels.JobStatus;
import stirling.software.SPDF.r50compress.R50CompressModels.R50CompressException;
import stirling.software.SPDF.r50compress.R50CompressModels.ServiceResult;
import stirling.software.SPDF.r50compress.R50CompressModels.UpdateCompressionJobRequest;
import stirling.software.SPDF.r50compress.R50CompressModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F50 Deep Compression MRC + JBIG2/JPEG2K jobs. Enforces strict
 * validation, SHA-256 payload digests, HMAC-SHA256 compression tags verified in constant time,
 * per-tenant circuit breaking, adaptive token-bucket rate limiting, idempotency replay/mismatch,
 * optimistic locking, immutable usage ledger writes, and CloudEvents 1.0 + SSE fan-out.
 */
@Service
public class R50CompressService {

    public static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/deep-compression-mrc-jbig2-jpeg2k";
    public static final String EVENT_TYPE_CREATED = "stirling.pdf.deep_compression.job.created";
    public static final String EVENT_TYPE_REPLAYED = "stirling.pdf.deep_compression.job.replayed";
    public static final String EVENT_TYPE_READ = "stirling.pdf.deep_compression.job.read";
    public static final String EVENT_TYPE_UPDATED = "stirling.pdf.deep_compression.job.updated";
    public static final String EVENT_TYPE_DELETED = "stirling.pdf.deep_compression.job.deleted";

    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private static final int CB_FAILURE_THRESHOLD = 5;
    private static final Duration CB_WINDOW = Duration.ofSeconds(30);
    private static final Duration CB_OPEN_DURATION = Duration.ofSeconds(30);

    private static final double DEFAULT_BUCKET_CAPACITY = 20.0;
    private static final double DEFAULT_REFILL_PER_SECOND = 10.0;

    private final R50CompressRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacKey;

    private final ConcurrentHashMap<String, CircuitBreakerState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmitters =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<CloudEventEnvelope> recentEvents =
            new CopyOnWriteArrayList<>();

    private final double bucketCapacity;
    private final double refillPerSecond;

    private static final class CircuitBreakerState {
        private final Deque<Instant> failureTimestamps = new ArrayDeque<>();
        private Instant openUntil = Instant.EPOCH;

        synchronized boolean isOpen(Instant now) {
            if (openUntil.isAfter(now)) {
                return true;
            }
            prune(now);
            return false;
        }

        synchronized void recordFailure(Instant now) {
            prune(now);
            failureTimestamps.addLast(now);
            if (failureTimestamps.size() >= CB_FAILURE_THRESHOLD) {
                openUntil = now.plus(CB_OPEN_DURATION);
                failureTimestamps.clear();
            }
        }

        synchronized void recordSuccess(Instant now) {
            prune(now);
            openUntil = Instant.EPOCH;
        }

        private void prune(Instant now) {
            Instant cutoff = now.minus(CB_WINDOW);
            while (!failureTimestamps.isEmpty() && failureTimestamps.peekFirst().isBefore(cutoff)) {
                failureTimestamps.removeFirst();
            }
        }
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(double capacity, double refillPerSecond, long nowNanos) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillNanos = nowNanos;
        }

        synchronized boolean tryConsume(long nowNanos) {
            long elapsedNanos = Math.max(0L, nowNanos - lastRefillNanos);
            double replenished = (elapsedNanos / 1_000_000_000.0) * refillPerSecond;
            tokens = Math.min(capacity, tokens + replenished);
            lastRefillNanos = nowNanos;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    @Autowired
    public R50CompressService(
            R50CompressRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r50.compress.hmac-secret:}") String configuredSecret) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                resolveHmacKey(configuredSecret),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R50CompressService(
            R50CompressRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            byte[] hmacKey,
            double bucketCapacity,
            double refillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.bucketCapacity = bucketCapacity;
        this.refillPerSecond = refillPerSecond;
    }

    public ServiceResult<CompressionJobRecord> createJob(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateCompressionJobRequest request,
            String correlationId) {
        enforceGuards(tenantId);
        if (request == null) {
            throw badRequest("INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String documentName = validateDocumentName(request.documentName());
        CodecProfile codecProfile = parseCodecProfile(request.codecProfile());
        int targetDpi = validateTargetDpi(request.targetDpi());
        int qualityPct = validateQualityPct(request.qualityPct());
        boolean preserveTextLayer =
                request.preserveTextLayer() == null || request.preserveTextLayer();
        long sourceBytes = validateSourceBytes(request.sourceBytes());

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        documentName,
                        codecProfile,
                        targetDpi,
                        qualityPct,
                        preserveTextLayer,
                        sourceBytes);

        Optional<CompressionJobRecord> existingOpt;
        try {
            existingOpt = repository.findJobByIdempotencyKey(tenantId, idempotencyKey);
            recordSuccess(tenantId);
        } catch (R50CompressException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }

        if (existingOpt.isPresent()) {
            CompressionJobRecord existing = existingOpt.get();
            if (!constantTimeEqualsHex(existing.payloadSha256(), payloadSha256)) {
                throw new R50CompressException(
                        409,
                        "IDEMPOTENCY_PAYLOAD_MISMATCH",
                        "Idempotency-Key was already used with a different payload",
                        false);
            }
            recordUsageAndEmit(
                    existing,
                    "CREATE_REPLAY",
                    actorId,
                    idempotencyKey,
                    200,
                    EVENT_TYPE_REPLAYED,
                    correlationId);
            return new ServiceResult<>(200, existing, true);
        }

        Instant now = clock.instant();
        String jobId = "r50_" + UUID.randomUUID().toString().replace("-", "");
        String compressionHmac =
                computeCompressionHmac(tenantId, jobId, payloadSha256, codecProfile);

        CompressionJobRecord newJob =
                new CompressionJobRecord(
                        jobId,
                        tenantId,
                        idempotencyKey,
                        documentName,
                        codecProfile,
                        targetDpi,
                        qualityPct,
                        preserveTextLayer,
                        sourceBytes,
                        compressionHmac,
                        JobStatus.QUEUED,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        try {
            repository.insertJob(newJob);
            recordSuccess(tenantId);
        } catch (R50CompressException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }

        recordUsageAndEmit(
                newJob, "CREATE", actorId, idempotencyKey, 201, EVENT_TYPE_CREATED, correlationId);
        return new ServiceResult<>(201, newJob, false);
    }

    public CompressionJobRecord getJob(
            String tenantId, String actorId, String id, String correlationId) {
        enforceGuards(tenantId);
        CompressionJobRecord job = requireJob(tenantId, id);
        recordUsageAndEmit(
                job, "READ", actorId, job.idempotencyKey(), 200, EVENT_TYPE_READ, correlationId);
        return job;
    }

    public List<CompressionJobRecord> listJobs(String tenantId, int limit, int offset) {
        enforceGuards(tenantId);
        try {
            List<CompressionJobRecord> jobs = repository.listJobs(tenantId, limit, offset);
            recordSuccess(tenantId);
            return jobs;
        } catch (R50CompressException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
    }

    public CompressionJobRecord updateJob(
            String tenantId,
            String actorId,
            String id,
            UpdateCompressionJobRequest request,
            String correlationId) {
        enforceGuards(tenantId);
        if (request == null) {
            throw badRequest("INVALID_REQUEST", "Request body is required");
        }
        if (request.version() == null || request.version() < 1) {
            throw badRequest("INVALID_VERSION", "version must be >= 1 for optimistic locking");
        }

        CompressionJobRecord current = requireJob(tenantId, id);
        int expectedVersion = request.version();
        if (current.version() != expectedVersion) {
            throw new R50CompressException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Job version conflict: expected "
                            + expectedVersion
                            + " but current is "
                            + current.version(),
                    false);
        }

        String documentName =
                request.documentName() == null
                        ? current.documentName()
                        : validateDocumentName(request.documentName());
        CodecProfile codecProfile =
                request.codecProfile() == null
                        ? current.codecProfile()
                        : parseCodecProfile(request.codecProfile());
        int targetDpi =
                request.targetDpi() == null
                        ? current.targetDpi()
                        : validateTargetDpi(request.targetDpi());
        int qualityPct =
                request.qualityPct() == null
                        ? current.qualityPct()
                        : validateQualityPct(request.qualityPct());
        boolean preserveTextLayer =
                request.preserveTextLayer() == null
                        ? current.preserveTextLayer()
                        : request.preserveTextLayer();
        long sourceBytes =
                request.sourceBytes() == null
                        ? current.sourceBytes()
                        : validateSourceBytes(request.sourceBytes());
        JobStatus status =
                request.status() == null ? current.status() : parseJobStatus(request.status());

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        documentName,
                        codecProfile,
                        targetDpi,
                        qualityPct,
                        preserveTextLayer,
                        sourceBytes);
        String compressionHmac = computeCompressionHmac(tenantId, id, payloadSha256, codecProfile);

        CompressionJobRecord updated =
                new CompressionJobRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        documentName,
                        codecProfile,
                        targetDpi,
                        qualityPct,
                        preserveTextLayer,
                        sourceBytes,
                        compressionHmac,
                        status,
                        payloadSha256,
                        expectedVersion + 1,
                        current.createdBy(),
                        current.createdAt(),
                        clock.instant());

        boolean applied;
        try {
            applied = repository.updateJobOptimistic(updated, expectedVersion);
            recordSuccess(tenantId);
        } catch (R50CompressException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
        if (!applied) {
            throw new R50CompressException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Job was concurrently modified; please retry with latest version",
                    false);
        }

        recordUsageAndEmit(
                updated,
                "UPDATE",
                actorId,
                updated.idempotencyKey(),
                200,
                EVENT_TYPE_UPDATED,
                correlationId);
        return updated;
    }

    public void deleteJob(String tenantId, String actorId, String id, String correlationId) {
        enforceGuards(tenantId);
        CompressionJobRecord existing = requireJob(tenantId, id);

        emitCloudEvent(
                existing,
                EVENT_TYPE_DELETED,
                204,
                correlationId == null || correlationId.isBlank()
                        ? UUID.randomUUID().toString()
                        : correlationId);

        boolean deleted;
        try {
            deleted = repository.deleteJob(tenantId, id);
            recordSuccess(tenantId);
        } catch (R50CompressException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
        if (!deleted) {
            throw new R50CompressException(
                    404, "JOB_NOT_FOUND", "Compression job not found", false);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String jobIdFilter, int limit) {
        enforceGuards(tenantId);
        return repository.listUsage(tenantId, jobIdFilter, limit);
    }

    public SseEmitter subscribeEvents(String tenantId) {
        enforceGuards(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(ex -> list.remove(emitter));
        return emitter;
    }

    public List<CloudEventEnvelope> getRecentEventsForTenant(String tenantId) {
        return recentEvents.stream().filter(ev -> tenantId.equals(ev.tenantid())).toList();
    }

    public boolean verifyCompressionHmac(CompressionJobRecord job) {
        if (job == null || job.compressionHmac() == null) {
            return false;
        }
        String expected =
                computeCompressionHmac(
                        job.tenantId(), job.id(), job.payloadSha256(), job.codecProfile());
        return constantTimeEqualsHex(expected, job.compressionHmac());
    }

    public void recordBackendFailure(String tenantId) {
        circuitBreakers
                .computeIfAbsent(tenantId, k -> new CircuitBreakerState())
                .recordFailure(clock.instant());
    }

    public void resetCircuitBreaker(String tenantId) {
        circuitBreakers.remove(tenantId);
    }

    private void recordSuccess(String tenantId) {
        CircuitBreakerState state = circuitBreakers.get(tenantId);
        if (state != null) {
            state.recordSuccess(clock.instant());
        }
    }

    private CompressionJobRecord requireJob(String tenantId, String id) {
        if (id == null || id.isBlank()) {
            throw badRequest("INVALID_ID", "Job id must not be blank");
        }
        Optional<CompressionJobRecord> found;
        try {
            found = repository.findJobById(tenantId, id.trim());
            recordSuccess(tenantId);
        } catch (R50CompressException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
        return found.orElseThrow(
                () ->
                        new R50CompressException(
                                404, "JOB_NOT_FOUND", "Compression job not found", false));
    }

    private void enforceGuards(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw badRequest("MISSING_TENANT", "Authenticated tenantId is required");
        }
        CircuitBreakerState cb =
                circuitBreakers.computeIfAbsent(tenantId, k -> new CircuitBreakerState());
        if (cb.isOpen(clock.instant())) {
            throw new R50CompressException(
                    503,
                    "CIRCUIT_BREAKER_OPEN",
                    "Compression service circuit breaker is open for tenant",
                    true);
        }
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new TokenBucket(bucketCapacity, refillPerSecond, System.nanoTime()));
        if (!bucket.tryConsume(System.nanoTime())) {
            throw new R50CompressException(
                    429,
                    "RATE_LIMITED",
                    "Adaptive token-bucket rate limit exceeded for tenant",
                    true);
        }
    }

    private void recordUsageAndEmit(
            CompressionJobRecord job,
            String operation,
            String actorId,
            String idempotencyKey,
            int httpStatus,
            String eventType,
            String correlationId) {
        String safeCorrelationId =
                (correlationId == null || correlationId.isBlank())
                        ? UUID.randomUUID().toString()
                        : correlationId.trim();
        UsageLedgerRecord usage =
                new UsageLedgerRecord(
                        "u50_" + UUID.randomUUID().toString().replace("-", ""),
                        job.tenantId(),
                        job.id(),
                        operation,
                        actorId == null || actorId.isBlank() ? "system" : actorId,
                        idempotencyKey,
                        job.sourceBytes(),
                        httpStatus,
                        eventType,
                        safeCorrelationId,
                        clock.instant());
        repository.insertUsage(usage);
        emitCloudEvent(job, eventType, httpStatus, safeCorrelationId);
    }

    private void emitCloudEvent(
            CompressionJobRecord job, String eventType, int httpStatus, String correlationId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jobId", job.id());
        data.put("documentName", job.documentName());
        data.put("codecProfile", job.codecProfile().name());
        data.put("targetDpi", job.targetDpi());
        data.put("qualityPct", job.qualityPct());
        data.put("preserveTextLayer", job.preserveTextLayer());
        data.put("sourceBytes", job.sourceBytes());
        data.put("status", job.status().name());
        data.put("version", job.version());
        data.put("httpStatus", httpStatus);
        data.put("payloadSha256", job.payloadSha256());

        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        "ev_" + UUID.randomUUID().toString().replace("-", ""),
                        EVENT_SOURCE,
                        eventType,
                        clock.instant().toString(),
                        "application/json",
                        job.tenantId(),
                        correlationId,
                        data);

        recentEvents.add(envelope);
        while (recentEvents.size() > 500) {
            recentEvents.remove(0);
        }

        CopyOnWriteArrayList<SseEmitter> emitters = sseEmitters.get(job.tenantId());
        if (emitters != null && !emitters.isEmpty()) {
            String json;
            try {
                json = objectMapper.writeValueAsString(envelope);
            } catch (JacksonException ex) {
                return;
            }
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name(eventType).id(envelope.id()).data(json));
                } catch (IOException ex) {
                    emitters.remove(emitter);
                }
            }
        }
    }

    private String computePayloadSha256(
            String tenantId,
            String documentName,
            CodecProfile codecProfile,
            int targetDpi,
            int qualityPct,
            boolean preserveTextLayer,
            long sourceBytes) {
        String canonical =
                tenantId
                        + "|"
                        + documentName
                        + "|"
                        + codecProfile.name()
                        + "|"
                        + targetDpi
                        + "|"
                        + qualityPct
                        + "|"
                        + preserveTextLayer
                        + "|"
                        + sourceBytes;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String computeCompressionHmac(
            String tenantId, String jobId, String payloadSha256, CodecProfile codecProfile) {
        String input = tenantId + ":" + jobId + ":" + codecProfile.name() + ":" + payloadSha256;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            return HEX.formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static boolean constantTimeEqualsHex(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header or field required");
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be <= 128 chars");
        }
        return trimmed;
    }

    private static String validateDocumentName(String documentName) {
        if (documentName == null || documentName.isBlank()) {
            throw badRequest("INVALID_DOCUMENT_NAME", "documentName must not be blank");
        }
        String trimmed = documentName.trim();
        if (trimmed.length() > 255) {
            throw badRequest("INVALID_DOCUMENT_NAME", "documentName must be <= 255 characters");
        }
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\")) {
            throw badRequest(
                    "INVALID_DOCUMENT_NAME", "documentName must not contain path traversal tokens");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) < 32) {
                throw badRequest(
                        "INVALID_DOCUMENT_NAME", "documentName must not contain control chars");
            }
        }
        return trimmed;
    }

    private static CodecProfile parseCodecProfile(String raw) {
        if (raw == null || raw.isBlank()) {
            throw badRequest("INVALID_CODEC_PROFILE", "codecProfile is required");
        }
        try {
            return CodecProfile.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest(
                    "INVALID_CODEC_PROFILE",
                    "codecProfile must be one of MRC_JBIG2_LOSSLESS, MRC_JPEG2K_BALANCED, "
                            + "JBIG2_SYMBOL_DICT, JPEG2K_HIGH_RATIO");
        }
    }

    private static JobStatus parseJobStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw badRequest("INVALID_STATUS", "status must not be blank");
        }
        try {
            return JobStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest(
                    "INVALID_STATUS", "status must be one of QUEUED, COMPRESSED, VERIFIED, FAILED");
        }
    }

    private static int validateTargetDpi(Integer targetDpi) {
        if (targetDpi == null || targetDpi < 72 || targetDpi > 600) {
            throw badRequest("INVALID_TARGET_DPI", "targetDpi must be between 72 and 600");
        }
        return targetDpi;
    }

    private static int validateQualityPct(Integer qualityPct) {
        if (qualityPct == null || qualityPct < 20 || qualityPct > 100) {
            throw badRequest("INVALID_QUALITY_PCT", "qualityPct must be between 20 and 100");
        }
        return qualityPct;
    }

    private static long validateSourceBytes(Long sourceBytes) {
        if (sourceBytes == null || sourceBytes < 1L) {
            throw badRequest("INVALID_SOURCE_BYTES", "sourceBytes must be >= 1");
        }
        return sourceBytes;
    }

    private static R50CompressException badRequest(String code, String message) {
        return new R50CompressException(400, code, message, false);
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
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
