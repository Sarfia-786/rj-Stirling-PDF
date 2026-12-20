package stirling.software.SPDF.r64asyncgrpc;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.AsyncGrpcJobRecord;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.CloudEventEnvelope;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.CreateAsyncGrpcJobRequest;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.JobStatus;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.PriorityClass;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.R64AsyncGrpcException;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.ServiceResult;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.UpdateAsyncGrpcJobRequest;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F64 (High-Throughput Async gRPC/S3 API). Enforces validation, S3 URI
 * safety checks, idempotency replay/conflict checks, SHA-256 payload hashing, HMAC-SHA256 job
 * sealing, optimistic locking, per-tenant token-bucket rate limiting, circuit breaking, and SSE
 * CloudEvents.
 */
@Service
public class R64AsyncGrpcService {

    private static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/high-throughput-async-grpc-s3-api";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_DURATION_MS = 30_000L;

    private final R64AsyncGrpcRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacSecret;
    private final double maxTokens;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    @Autowired
    public R64AsyncGrpcService(
            R64AsyncGrpcRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r64.grpc.hmac-secret:stirling-r64-grpc-default-hmac-key-32b}")
                    String hmacSecretValue,
            @Value("${stirling.r64.grpc.rate-limit.capacity:60.0}") double maxTokens,
            @Value("${stirling.r64.grpc.rate-limit.refill-per-sec:10.0}")
                    double refillTokensPerSecond) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                hmacSecretValue.getBytes(StandardCharsets.UTF_8),
                maxTokens,
                refillTokensPerSecond);
    }

    public R64AsyncGrpcService(
            R64AsyncGrpcRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            byte[] hmacSecret,
            double maxTokens,
            double refillTokensPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacSecret == null || hmacSecret.length < 16) {
            throw new IllegalArgumentException("hmacSecret must be at least 16 bytes");
        }
        this.hmacSecret = hmacSecret.clone();
        this.maxTokens = Math.max(1.0, maxTokens);
        this.refillTokensPerSecond = Math.max(0.0001, refillTokensPerSecond);
    }

    public ServiceResult<AsyncGrpcJobRecord> createJob(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateAsyncGrpcJobRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String pipelineName = validatePipelineName(request.pipelineName());
        String inputS3Uri = validateS3Uri(request.inputS3Uri(), "inputS3Uri");
        String outputS3Uri = validateS3Uri(request.outputS3Uri(), "outputS3Uri");
        int workerConcurrency = validateWorkerConcurrency(request.workerConcurrency());
        PriorityClass priorityClass = parsePriorityClass(request.priorityClass());

        String canonicalPayload =
                canonicalCreatePayload(
                        pipelineName, inputS3Uri, outputS3Uri, workerConcurrency, priorityClass);
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<AsyncGrpcJobRecord> existing =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> repository.findJobByIdempotencyKey(tenantId, idempotencyKey));
        if (existing.isPresent()) {
            AsyncGrpcJobRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new R64AsyncGrpcException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload",
                        false);
            }
            return new ServiceResult<>(200, prev, true);
        }

        Instant now = Instant.now(clock);
        String id = "grpc_" + UUID.randomUUID().toString().replace("-", "");
        JobStatus initialStatus = JobStatus.QUEUED;
        String jobHmac =
                computeJobHmac(
                        tenantId,
                        id,
                        pipelineName,
                        inputS3Uri,
                        outputS3Uri,
                        workerConcurrency,
                        priorityClass,
                        initialStatus,
                        1);

        AsyncGrpcJobRecord record =
                new AsyncGrpcJobRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        pipelineName,
                        inputS3Uri,
                        outputS3Uri,
                        workerConcurrency,
                        priorityClass,
                        jobHmac,
                        initialStatus,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        AsyncGrpcJobRecord saved =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            AsyncGrpcJobRecord inserted = repository.insertJob(record);
                            repository.insertUsage(
                                    new UsageLedgerRecord(
                                            "use_" + UUID.randomUUID().toString().replace("-", ""),
                                            tenantId,
                                            inserted.id(),
                                            "CREATE",
                                            actorId,
                                            idempotencyKey,
                                            inserted.workerConcurrency(),
                                            201,
                                            "stirling.r64.grpc.job.created.v1",
                                            correlationId,
                                            now));
                            return inserted;
                        });

        publishEvent(
                tenantId,
                "stirling.r64.grpc.job.created.v1",
                correlationId,
                Map.of(
                        "jobId", saved.id(),
                        "pipelineName", saved.pipelineName(),
                        "priorityClass", saved.priorityClass().name(),
                        "workerConcurrency", saved.workerConcurrency(),
                        "status", saved.status().name(),
                        "version", saved.version()));
        return new ServiceResult<>(201, saved, false);
    }

    public List<AsyncGrpcJobRecord> listJobs(String tenantId, int limit, int offset) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listJobs(tenantId, limit, offset));
    }

    public AsyncGrpcJobRecord getJob(
            String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R64AsyncGrpcException(400, "INVALID_ID", "Job ID is required", false);
        }
        return executeWithCircuitBreaker(
                tenantId,
                () ->
                        repository
                                .findJobById(tenantId, id.trim())
                                .orElseThrow(
                                        () ->
                                                new R64AsyncGrpcException(
                                                        404,
                                                        "ASYNC_GRPC_JOB_NOT_FOUND",
                                                        "Async gRPC/S3 job not found: " + id,
                                                        false)));
    }

    public AsyncGrpcJobRecord updateJob(
            String tenantId,
            String actorId,
            String id,
            UpdateAsyncGrpcJobRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }
        if (request.version() == null || request.version() < 1) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_VERSION", "Expected version >= 1 is required", false);
        }

        AsyncGrpcJobRecord current = getJob(tenantId, actorId, id, correlationId);
        if (current.version() != request.version()) {
            throw new R64AsyncGrpcException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Async gRPC/S3 job version mismatch: expected "
                            + request.version()
                            + " but current is "
                            + current.version(),
                    false);
        }

        String nextPipelineName =
                request.pipelineName() == null
                        ? current.pipelineName()
                        : validatePipelineName(request.pipelineName());
        String nextInputS3Uri =
                request.inputS3Uri() == null
                        ? current.inputS3Uri()
                        : validateS3Uri(request.inputS3Uri(), "inputS3Uri");
        String nextOutputS3Uri =
                request.outputS3Uri() == null
                        ? current.outputS3Uri()
                        : validateS3Uri(request.outputS3Uri(), "outputS3Uri");
        int nextConcurrency =
                request.workerConcurrency() == null
                        ? current.workerConcurrency()
                        : validateWorkerConcurrency(request.workerConcurrency());
        PriorityClass nextPriority =
                request.priorityClass() == null
                        ? current.priorityClass()
                        : parsePriorityClass(request.priorityClass());
        JobStatus nextStatus =
                request.status() == null ? current.status() : parseStatus(request.status());

        int nextVersion = current.version() + 1;
        Instant now = Instant.now(clock);
        String nextPayloadSha =
                sha256Hex(
                        canonicalCreatePayload(
                                nextPipelineName,
                                nextInputS3Uri,
                                nextOutputS3Uri,
                                nextConcurrency,
                                nextPriority));
        String nextHmac =
                computeJobHmac(
                        tenantId,
                        current.id(),
                        nextPipelineName,
                        nextInputS3Uri,
                        nextOutputS3Uri,
                        nextConcurrency,
                        nextPriority,
                        nextStatus,
                        nextVersion);

        AsyncGrpcJobRecord updated =
                new AsyncGrpcJobRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        nextPipelineName,
                        nextInputS3Uri,
                        nextOutputS3Uri,
                        nextConcurrency,
                        nextPriority,
                        nextHmac,
                        nextStatus,
                        nextPayloadSha,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        boolean ok =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            boolean applied =
                                    repository.updateJobOptimistic(updated, request.version());
                            if (applied) {
                                repository.insertUsage(
                                        new UsageLedgerRecord(
                                                "use_"
                                                        + UUID.randomUUID()
                                                                .toString()
                                                                .replace("-", ""),
                                                tenantId,
                                                updated.id(),
                                                "UPDATE",
                                                actorId,
                                                updated.idempotencyKey(),
                                                updated.workerConcurrency(),
                                                200,
                                                "stirling.r64.grpc.job.updated.v1",
                                                correlationId,
                                                now));
                            }
                            return applied;
                        });
        if (!ok) {
            throw new R64AsyncGrpcException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Async gRPC/S3 job was modified concurrently; retry with latest version",
                    false);
        }

        publishEvent(
                tenantId,
                "stirling.r64.grpc.job.updated.v1",
                correlationId,
                Map.of(
                        "jobId", updated.id(),
                        "pipelineName", updated.pipelineName(),
                        "priorityClass", updated.priorityClass().name(),
                        "workerConcurrency", updated.workerConcurrency(),
                        "status", updated.status().name(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteJob(String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R64AsyncGrpcException(400, "INVALID_ID", "Job ID is required", false);
        }
        boolean deleted =
                executeWithCircuitBreaker(
                        tenantId, () -> repository.deleteJob(tenantId, id.trim()));
        if (!deleted) {
            throw new R64AsyncGrpcException(
                    404, "ASYNC_GRPC_JOB_NOT_FOUND", "Async gRPC/S3 job not found: " + id, false);
        }
        publishEvent(
                tenantId,
                "stirling.r64.grpc.job.deleted.v1",
                correlationId,
                Map.of("jobId", id.trim(), "deletedBy", actorId));
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String jobId, int limit) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listUsage(tenantId, jobId, limit));
    }

    public SseEmitter subscribeEvents(String tenantId) {
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(tenantId, ignored -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());
        return emitter;
    }

    public void recordBackendFailure(String tenantId) {
        CircuitState state =
                circuitBreakers.computeIfAbsent(tenantId, ignored -> new CircuitState());
        int failures = state.consecutiveFailures.incrementAndGet();
        if (failures >= CIRCUIT_FAILURE_THRESHOLD) {
            state.openUntilEpochMs.set(clock.millis() + CIRCUIT_OPEN_DURATION_MS);
        }
    }

    private void recordBackendSuccess(String tenantId) {
        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null) {
            state.consecutiveFailures.set(0);
            state.openUntilEpochMs.set(0L);
        }
    }

    private void enforceGuardrails(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        ignored ->
                                new TokenBucket(maxTokens, refillTokensPerSecond, clock.millis()));
        if (!bucket.tryConsume(clock.millis())) {
            throw new R64AsyncGrpcException(
                    429,
                    "RATE_LIMITED",
                    "Too many async gRPC/S3 requests for tenant; retry later",
                    true);
        }

        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null && clock.millis() < state.openUntilEpochMs.get()) {
            throw new R64AsyncGrpcException(
                    503,
                    "CIRCUIT_OPEN",
                    "Async gRPC/S3 backend circuit breaker is open; retry later",
                    true);
        }
    }

    private <T> T executeWithCircuitBreaker(String tenantId, CheckedSupplier<T> supplier) {
        try {
            T result = supplier.get();
            recordBackendSuccess(tenantId);
            return result;
        } catch (R64AsyncGrpcException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
    }

    private void publishEvent(
            String tenantId, String eventType, String correlationId, Map<String, Object> data) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        EVENT_SOURCE,
                        eventType,
                        Instant.now(clock).toString(),
                        "application/json",
                        tenantId,
                        correlationId,
                        new LinkedHashMap<>(data));
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventType).data(json));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    private String computeJobHmac(
            String tenantId,
            String id,
            String pipelineName,
            String inputS3Uri,
            String outputS3Uri,
            int workerConcurrency,
            PriorityClass priorityClass,
            JobStatus status,
            int version) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        id,
                        pipelineName,
                        inputS3Uri,
                        outputS3Uri,
                        Integer.toString(workerConcurrency),
                        priorityClass.name(),
                        status.name(),
                        Integer.toString(version));
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacSecret, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", ex);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String canonicalCreatePayload(
            String pipelineName,
            String inputS3Uri,
            String outputS3Uri,
            int workerConcurrency,
            PriorityClass priorityClass) {
        return String.join(
                "|",
                pipelineName,
                inputS3Uri,
                outputS3Uri,
                Integer.toString(workerConcurrency),
                priorityClass.name());
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw new R64AsyncGrpcException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required", false);
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw new R64AsyncGrpcException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters",
                    false);
        }
        return trimmed;
    }

    private static String validatePipelineName(String pipelineName) {
        if (pipelineName == null || pipelineName.isBlank()) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_PIPELINE_NAME", "pipelineName is required", false);
        }
        String trimmed = pipelineName.trim();
        if (trimmed.length() > 255) {
            throw new R64AsyncGrpcException(
                    400,
                    "INVALID_PIPELINE_NAME",
                    "pipelineName must be at most 255 characters",
                    false);
        }
        return trimmed;
    }

    private static String validateS3Uri(String uri, String fieldName) {
        if (uri == null || uri.isBlank()) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_S3_URI", fieldName + " is required", false);
        }
        String trimmed = uri.trim();
        if (!trimmed.startsWith("s3://") || trimmed.length() <= 5 || trimmed.contains("..")) {
            throw new R64AsyncGrpcException(
                    400,
                    "INVALID_S3_URI",
                    fieldName + " must be a valid s3:// URI without path traversal",
                    false);
        }
        if (trimmed.length() > 1024) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_S3_URI", fieldName + " must be at most 1024 characters", false);
        }
        return trimmed;
    }

    private static int validateWorkerConcurrency(Integer workerConcurrency) {
        if (workerConcurrency == null || workerConcurrency < 1 || workerConcurrency > 256) {
            throw new R64AsyncGrpcException(
                    400,
                    "INVALID_WORKER_CONCURRENCY",
                    "workerConcurrency must be between 1 and 256 inclusive",
                    false);
        }
        return workerConcurrency;
    }

    private static PriorityClass parsePriorityClass(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_PRIORITY_CLASS", "priorityClass is required", false);
        }
        try {
            return PriorityClass.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_PRIORITY_CLASS", "Unsupported priorityClass: " + raw, false);
        }
    }

    private static JobStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R64AsyncGrpcException(400, "INVALID_STATUS", "status is required", false);
        }
        try {
            return JobStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R64AsyncGrpcException(
                    400, "INVALID_STATUS", "Unsupported status: " + raw, false);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get();
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerMs;
        private double tokens;
        private long lastRefillMs;

        TokenBucket(double capacity, double refillPerSecond, long nowMs) {
            this.capacity = capacity;
            this.refillPerMs = refillPerSecond / 1000.0;
            this.tokens = capacity;
            this.lastRefillMs = nowMs;
        }

        synchronized boolean tryConsume(long nowMs) {
            long elapsed = Math.max(0L, nowMs - lastRefillMs);
            if (elapsed > 0L) {
                tokens = Math.min(capacity, tokens + elapsed * refillPerMs);
                lastRefillMs = nowMs;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private static final class CircuitState {
        final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        final AtomicLong openUntilEpochMs = new AtomicLong(0L);
    }
}
