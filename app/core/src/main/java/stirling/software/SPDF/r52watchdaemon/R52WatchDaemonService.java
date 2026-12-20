package stirling.software.SPDF.r52watchdaemon;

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

import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.CloudEventEnvelope;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.CreateWatchDaemonRequest;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.DaemonStatus;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.R52WatchDaemonException;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.ServiceResult;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.SourceType;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.UpdateWatchDaemonRequest;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.UsageLedgerRecord;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.WatchDaemonRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F52 Watched-Folder & S3/R2 Batch Daemons. Enforces strict validation,
 * SHA-256 payload digests, HMAC-SHA256 daemon integrity tags verified in constant time, per-tenant
 * circuit breaking, adaptive token-bucket rate limiting, idempotency replay/mismatch, optimistic
 * locking, immutable usage ledger writes, and CloudEvents 1.0 + SSE fan-out.
 */
@Service
public class R52WatchDaemonService {

    public static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/watched-folder-s3-r2-batch-daemon";
    public static final String EVENT_TYPE_CREATED = "stirling.pdf.watch_daemon.created";
    public static final String EVENT_TYPE_REPLAYED = "stirling.pdf.watch_daemon.replayed";
    public static final String EVENT_TYPE_READ = "stirling.pdf.watch_daemon.read";
    public static final String EVENT_TYPE_UPDATED = "stirling.pdf.watch_daemon.updated";
    public static final String EVENT_TYPE_DELETED = "stirling.pdf.watch_daemon.deleted";

    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private static final int CB_FAILURE_THRESHOLD = 5;
    private static final Duration CB_WINDOW = Duration.ofSeconds(30);
    private static final Duration CB_OPEN_DURATION = Duration.ofSeconds(30);

    private static final double DEFAULT_BUCKET_CAPACITY = 20.0;
    private static final double DEFAULT_REFILL_PER_SECOND = 10.0;

    private final R52WatchDaemonRepository repository;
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
    public R52WatchDaemonService(
            R52WatchDaemonRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r52.watchdaemon.hmac-secret:}") String configuredSecret) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                resolveHmacKey(configuredSecret),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R52WatchDaemonService(
            R52WatchDaemonRepository repository,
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

    public ServiceResult<WatchDaemonRecord> createDaemon(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateWatchDaemonRequest request,
            String correlationId) {
        enforceGuards(tenantId);
        if (request == null) {
            throw badRequest("INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String daemonName = validateDaemonName(request.daemonName());
        SourceType sourceType = parseSourceType(request.sourceType());
        String sourceUri = validateSourceUri(sourceType, request.sourceUri());
        int pollIntervalSec = validatePollIntervalSec(request.pollIntervalSec());
        int maxBatchSize = validateMaxBatchSize(request.maxBatchSize());
        boolean deleteOnSuccess = Boolean.TRUE.equals(request.deleteOnSuccess());

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        daemonName,
                        sourceType,
                        sourceUri,
                        pollIntervalSec,
                        maxBatchSize,
                        deleteOnSuccess);

        Optional<WatchDaemonRecord> existingOpt;
        try {
            existingOpt = repository.findDaemonByIdempotencyKey(tenantId, idempotencyKey);
            recordSuccess(tenantId);
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }

        if (existingOpt.isPresent()) {
            WatchDaemonRecord existing = existingOpt.get();
            if (!constantTimeEqualsHex(existing.payloadSha256(), payloadSha256)) {
                throw new R52WatchDaemonException(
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
        String daemonId = "r52_" + UUID.randomUUID().toString().replace("-", "");
        String daemonHmac = computeDaemonHmac(tenantId, daemonId, payloadSha256, sourceType);

        WatchDaemonRecord newDaemon =
                new WatchDaemonRecord(
                        daemonId,
                        tenantId,
                        idempotencyKey,
                        daemonName,
                        sourceType,
                        sourceUri,
                        pollIntervalSec,
                        maxBatchSize,
                        deleteOnSuccess,
                        daemonHmac,
                        DaemonStatus.ACTIVE,
                        payloadSha256,
                        1,
                        actorId == null || actorId.isBlank() ? "system" : actorId,
                        now,
                        now);

        try {
            repository.insertDaemon(newDaemon);
            recordSuccess(tenantId);
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }

        recordUsageAndEmit(
                newDaemon,
                "CREATE",
                actorId,
                idempotencyKey,
                201,
                EVENT_TYPE_CREATED,
                correlationId);
        return new ServiceResult<>(201, newDaemon, false);
    }

    public List<WatchDaemonRecord> listDaemons(String tenantId, int limit, int offset) {
        enforceGuards(tenantId);
        try {
            List<WatchDaemonRecord> items = repository.listDaemons(tenantId, limit, offset);
            recordSuccess(tenantId);
            return items;
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
    }

    public WatchDaemonRecord getDaemon(
            String tenantId, String actorId, String id, String correlationId) {
        enforceGuards(tenantId);
        WatchDaemonRecord found = requireDaemon(tenantId, id);
        recordUsageAndEmit(found, "READ", actorId, null, 200, EVENT_TYPE_READ, correlationId);
        return found;
    }

    public WatchDaemonRecord updateDaemon(
            String tenantId,
            String actorId,
            String id,
            UpdateWatchDaemonRequest request,
            String correlationId) {
        enforceGuards(tenantId);
        if (request == null) {
            throw badRequest("INVALID_REQUEST", "Request body is required");
        }
        if (request.version() == null || request.version() < 1) {
            throw badRequest(
                    "INVALID_VERSION", "version is required and must be >= 1 for optimistic lock");
        }

        WatchDaemonRecord existing = requireDaemon(tenantId, id);
        if (existing.version() != request.version()) {
            throw new R52WatchDaemonException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Watch daemon version mismatch; reload and retry",
                    false);
        }

        String daemonName =
                request.daemonName() == null
                        ? existing.daemonName()
                        : validateDaemonName(request.daemonName());
        SourceType sourceType =
                request.sourceType() == null
                        ? existing.sourceType()
                        : parseSourceType(request.sourceType());
        String sourceUri =
                request.sourceUri() == null
                        ? validateSourceUri(sourceType, existing.sourceUri())
                        : validateSourceUri(sourceType, request.sourceUri());
        int pollIntervalSec =
                request.pollIntervalSec() == null
                        ? existing.pollIntervalSec()
                        : validatePollIntervalSec(request.pollIntervalSec());
        int maxBatchSize =
                request.maxBatchSize() == null
                        ? existing.maxBatchSize()
                        : validateMaxBatchSize(request.maxBatchSize());
        boolean deleteOnSuccess =
                request.deleteOnSuccess() == null
                        ? existing.deleteOnSuccess()
                        : request.deleteOnSuccess();
        DaemonStatus status =
                request.status() == null ? existing.status() : parseDaemonStatus(request.status());

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        daemonName,
                        sourceType,
                        sourceUri,
                        pollIntervalSec,
                        maxBatchSize,
                        deleteOnSuccess);
        String daemonHmac = computeDaemonHmac(tenantId, existing.id(), payloadSha256, sourceType);
        Instant now = clock.instant();

        WatchDaemonRecord updated =
                new WatchDaemonRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        daemonName,
                        sourceType,
                        sourceUri,
                        pollIntervalSec,
                        maxBatchSize,
                        deleteOnSuccess,
                        daemonHmac,
                        status,
                        payloadSha256,
                        existing.version() + 1,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);

        boolean ok;
        try {
            ok = repository.updateDaemonOptimistic(updated, existing.version());
            recordSuccess(tenantId);
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
        if (!ok) {
            throw new R52WatchDaemonException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Concurrent update detected for watch daemon",
                    false);
        }

        recordUsageAndEmit(
                updated, "UPDATE", actorId, null, 200, EVENT_TYPE_UPDATED, correlationId);
        return updated;
    }

    public void deleteDaemon(String tenantId, String actorId, String id, String correlationId) {
        enforceGuards(tenantId);
        WatchDaemonRecord existing = requireDaemon(tenantId, id);
        String safeCorrelationId =
                (correlationId == null || correlationId.isBlank())
                        ? UUID.randomUUID().toString()
                        : correlationId.trim();
        boolean deleted;
        try {
            deleted = repository.deleteDaemon(tenantId, id);
            recordSuccess(tenantId);
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
        if (!deleted) {
            throw new R52WatchDaemonException(
                    404, "DAEMON_NOT_FOUND", "Watch daemon not found", false);
        }
        emitCloudEvent(existing, EVENT_TYPE_DELETED, 204, safeCorrelationId);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String daemonId, int limit) {
        enforceGuards(tenantId);
        try {
            List<UsageLedgerRecord> items = repository.listUsage(tenantId, daemonId, limit);
            recordSuccess(tenantId);
            return items;
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
    }

    public SseEmitter subscribeEvents(String tenantId) {
        enforceGuards(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(30).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(ex -> list.remove(emitter));
        return emitter;
    }

    public boolean verifyDaemonHmac(WatchDaemonRecord daemon) {
        String expected =
                computeDaemonHmac(
                        daemon.tenantId(),
                        daemon.id(),
                        daemon.payloadSha256(),
                        daemon.sourceType());
        return constantTimeEqualsHex(expected, daemon.daemonHmac());
    }

    public void recordBackendFailure(String tenantId) {
        circuitBreakers
                .computeIfAbsent(tenantId, k -> new CircuitBreakerState())
                .recordFailure(clock.instant());
    }

    public void recordSuccess(String tenantId) {
        circuitBreakers
                .computeIfAbsent(tenantId, k -> new CircuitBreakerState())
                .recordSuccess(clock.instant());
    }

    private WatchDaemonRecord requireDaemon(String tenantId, String id) {
        if (id == null || id.isBlank()) {
            throw badRequest("INVALID_ID", "Watch daemon id must not be blank");
        }
        Optional<WatchDaemonRecord> found;
        try {
            found = repository.findDaemonById(tenantId, id.trim());
            recordSuccess(tenantId);
        } catch (R52WatchDaemonException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
        return found.orElseThrow(
                () ->
                        new R52WatchDaemonException(
                                404, "DAEMON_NOT_FOUND", "Watch daemon not found", false));
    }

    private void enforceGuards(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw badRequest("MISSING_TENANT", "Authenticated tenantId is required");
        }
        CircuitBreakerState cb =
                circuitBreakers.computeIfAbsent(tenantId, k -> new CircuitBreakerState());
        if (cb.isOpen(clock.instant())) {
            throw new R52WatchDaemonException(
                    503,
                    "CIRCUIT_BREAKER_OPEN",
                    "Watch daemon service circuit breaker is open for tenant",
                    true);
        }
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new TokenBucket(bucketCapacity, refillPerSecond, System.nanoTime()));
        if (!bucket.tryConsume(System.nanoTime())) {
            throw new R52WatchDaemonException(
                    429,
                    "RATE_LIMITED",
                    "Adaptive token-bucket rate limit exceeded for tenant",
                    true);
        }
    }

    private void recordUsageAndEmit(
            WatchDaemonRecord daemon,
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
                        "u52_" + UUID.randomUUID().toString().replace("-", ""),
                        daemon.tenantId(),
                        daemon.id(),
                        operation,
                        actorId == null || actorId.isBlank() ? "system" : actorId,
                        idempotencyKey,
                        daemon.maxBatchSize(),
                        httpStatus,
                        eventType,
                        safeCorrelationId,
                        clock.instant());
        repository.insertUsage(usage);
        emitCloudEvent(daemon, eventType, httpStatus, safeCorrelationId);
    }

    private void emitCloudEvent(
            WatchDaemonRecord daemon, String eventType, int httpStatus, String correlationId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("daemonId", daemon.id());
        data.put("daemonName", daemon.daemonName());
        data.put("sourceType", daemon.sourceType().name());
        data.put("sourceUri", daemon.sourceUri());
        data.put("pollIntervalSec", daemon.pollIntervalSec());
        data.put("maxBatchSize", daemon.maxBatchSize());
        data.put("deleteOnSuccess", daemon.deleteOnSuccess());
        data.put("status", daemon.status().name());
        data.put("version", daemon.version());
        data.put("httpStatus", httpStatus);
        data.put("payloadSha256", daemon.payloadSha256());

        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        "ev_" + UUID.randomUUID().toString().replace("-", ""),
                        EVENT_SOURCE,
                        eventType,
                        clock.instant().toString(),
                        "application/json",
                        daemon.tenantId(),
                        correlationId,
                        data);

        recentEvents.add(envelope);
        while (recentEvents.size() > 500) {
            recentEvents.remove(0);
        }

        CopyOnWriteArrayList<SseEmitter> emitters = sseEmitters.get(daemon.tenantId());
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
            String daemonName,
            SourceType sourceType,
            String sourceUri,
            int pollIntervalSec,
            int maxBatchSize,
            boolean deleteOnSuccess) {
        String canonical =
                tenantId
                        + "|"
                        + daemonName
                        + "|"
                        + sourceType.name()
                        + "|"
                        + sourceUri
                        + "|"
                        + pollIntervalSec
                        + "|"
                        + maxBatchSize
                        + "|"
                        + deleteOnSuccess;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String computeDaemonHmac(
            String tenantId, String daemonId, String payloadSha256, SourceType sourceType) {
        String input = tenantId + ":" + daemonId + ":" + sourceType.name() + ":" + payloadSha256;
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

    private static String validateDaemonName(String daemonName) {
        if (daemonName == null || daemonName.isBlank()) {
            throw badRequest("INVALID_DAEMON_NAME", "daemonName must not be blank");
        }
        String trimmed = daemonName.trim();
        if (trimmed.length() > 255) {
            throw badRequest("INVALID_DAEMON_NAME", "daemonName must be <= 255 characters");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) < 32) {
                throw badRequest(
                        "INVALID_DAEMON_NAME", "daemonName must not contain control chars");
            }
        }
        return trimmed;
    }

    private static String validateSourceUri(SourceType sourceType, String sourceUri) {
        if (sourceUri == null || sourceUri.isBlank()) {
            throw badRequest("INVALID_SOURCE_URI", "sourceUri must not be blank");
        }
        String trimmed = sourceUri.trim();
        if (trimmed.length() > 1024) {
            throw badRequest("INVALID_SOURCE_URI", "sourceUri must be <= 1024 characters");
        }
        if (trimmed.contains("..")) {
            throw badRequest("INVALID_SOURCE_URI", "sourceUri must not contain path traversal");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) < 32) {
                throw badRequest("INVALID_SOURCE_URI", "sourceUri must not contain control chars");
            }
        }
        switch (sourceType) {
            case LOCAL_FOLDER -> {
                if (!trimmed.startsWith("/") && !trimmed.startsWith("file://")) {
                    throw badRequest(
                            "INVALID_SOURCE_URI",
                            "LOCAL_FOLDER sourceUri must start with '/' or 'file://'");
                }
            }
            case S3_BUCKET -> {
                if (!trimmed.startsWith("s3://")) {
                    throw badRequest(
                            "INVALID_SOURCE_URI", "S3_BUCKET sourceUri must start with 's3://'");
                }
            }
            case CLOUDFLARE_R2 -> {
                if (!trimmed.startsWith("r2://") && !trimmed.startsWith("s3://")) {
                    throw badRequest(
                            "INVALID_SOURCE_URI",
                            "CLOUDFLARE_R2 sourceUri must start with 'r2://' or 's3://'");
                }
            }
            case GCS_BUCKET -> {
                if (!trimmed.startsWith("gs://")) {
                    throw badRequest(
                            "INVALID_SOURCE_URI", "GCS_BUCKET sourceUri must start with 'gs://'");
                }
            }
        }
        return trimmed;
    }

    private static SourceType parseSourceType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw badRequest("INVALID_SOURCE_TYPE", "sourceType is required");
        }
        try {
            return SourceType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest(
                    "INVALID_SOURCE_TYPE",
                    "sourceType must be one of LOCAL_FOLDER, S3_BUCKET, CLOUDFLARE_R2, GCS_BUCKET");
        }
    }

    private static DaemonStatus parseDaemonStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw badRequest("INVALID_STATUS", "status must not be blank");
        }
        try {
            return DaemonStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw badRequest("INVALID_STATUS", "status must be one of ACTIVE, PAUSED, DRAINING");
        }
    }

    private static int validatePollIntervalSec(Integer pollIntervalSec) {
        if (pollIntervalSec == null || pollIntervalSec < 5 || pollIntervalSec > 3600) {
            throw badRequest(
                    "INVALID_POLL_INTERVAL_SEC", "pollIntervalSec must be between 5 and 3600");
        }
        return pollIntervalSec;
    }

    private static int validateMaxBatchSize(Integer maxBatchSize) {
        if (maxBatchSize == null || maxBatchSize < 1 || maxBatchSize > 1000) {
            throw badRequest("INVALID_MAX_BATCH_SIZE", "maxBatchSize must be between 1 and 1000");
        }
        return maxBatchSize;
    }

    private static R52WatchDaemonException badRequest(String code, String message) {
        return new R52WatchDaemonException(400, code, message, false);
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            byte[] keyBytes = configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
            if (keyBytes.length >= 32) {
                return keyBytes;
            }
        }
        byte[] generated = new byte[32];
        new SecureRandom().nextBytes(generated);
        return generated;
    }
}
