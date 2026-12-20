package stirling.software.SPDF.r07telemetry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.CreateTelemetryWindowRequest;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetrySampleRecord;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetrySloWindowRecord;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetryWindowListResponse;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.UpdateTelemetryWindowRequest;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.UsageLedgerRecord;
import stirling.software.SPDF.r07telemetry.R07TelemetryRepository.UpsertResult;

/**
 * Production domain service for R43-F11: head + tail-based adaptive sampling preserving 100% of
 * error, high-latency, and cost-anomaly traces, per-tenant sliding-window circuit breaker (5
 * failures / 30s), adaptive token-bucket rate limiter, and immutable usage metering.
 */
@Service
public class R07TelemetryService {

    public static final String EVENT_TYPE =
            "com.signet.r43.r07_telemetry_error_usage_metering_hook.v1";
    private static final int CB_FAILURE_THRESHOLD = 5;
    private static final Duration CB_WINDOW = Duration.ofSeconds(30);
    private static final int DEFAULT_BUCKET_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SEC = 10.0;

    public static final class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException(String message) {
            super(message);
        }
    }

    private static final class TokenBucket {
        double tokens;
        Instant lastRefill;

        TokenBucket(double tokens, Instant lastRefill) {
            this.tokens = tokens;
            this.lastRefill = lastRefill;
        }
    }

    private final R07TelemetryRepository repository;
    private final Clock clock;
    private final int bucketCapacity;
    private final Map<String, Deque<Instant>> tenantBreachTimestamps = new ConcurrentHashMap<>();
    private final Map<String, Instant> tenantCircuitOpenUntil = new ConcurrentHashMap<>();
    private final Map<String, TokenBucket> tenantBuckets = new ConcurrentHashMap<>();

    @Autowired
    public R07TelemetryService(R07TelemetryRepository repository) {
        this(repository, Clock.systemUTC(), DEFAULT_BUCKET_CAPACITY);
    }

    public R07TelemetryService(R07TelemetryRepository repository, Clock clock, int bucketCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
    }

    public UpsertResult createWindow(
            String tenantId,
            String principalId,
            String idempotencyKey,
            CreateTelemetryWindowRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        validateCreateRequest(req);

        String effectiveIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto_" + UUID.randomUUID()
                        : idempotencyKey.trim();

        String canonicalPayload =
                String.join(
                        "|",
                        req.serviceName().trim(),
                        Integer.toString(req.windowMinutes()),
                        Double.toString(req.errorRateBudget()),
                        Double.toString(req.p95LatencyBudgetMs()),
                        Double.toString(req.sampleRate()),
                        Double.toString(req.observedLatencyMs()),
                        Long.toString(req.errorCount()),
                        Long.toString(req.requestCount()),
                        Boolean.toString(req.costAnomaly()));
        String payloadSha256 = PlatformTokenCodec.sha256Hex(canonicalPayload);

        Instant now = clock.instant();
        SamplingDecision decision =
                evaluateAdaptiveSampling(
                        req.sampleRate(),
                        req.errorRateBudget(),
                        req.p95LatencyBudgetMs(),
                        req.observedLatencyMs(),
                        req.errorCount(),
                        req.requestCount(),
                        req.costAnomaly(),
                        payloadSha256);

        boolean degraded = updateTenantCircuitBreaker(tenantId, decision.sloBreached(), now);
        String id = "tel_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        TelemetrySloWindowRecord candidate =
                new TelemetrySloWindowRecord(
                        id,
                        tenantId,
                        effectiveIdemKey,
                        req.serviceName().trim(),
                        req.windowMinutes(),
                        req.errorRateBudget(),
                        req.p95LatencyBudgetMs(),
                        req.sampleRate(),
                        decision.effectiveSampleRate(),
                        req.observedLatencyMs(),
                        req.errorCount(),
                        req.requestCount(),
                        decision.retained(),
                        decision.reason(),
                        decision.sloBreached(),
                        degraded,
                        payloadSha256,
                        1L,
                        principalId,
                        now,
                        now);

        TelemetrySampleRecord sample =
                new TelemetrySampleRecord(
                        "smp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        id,
                        tenantId,
                        "trc_" + payloadSha256.substring(0, 16),
                        req.observedLatencyMs(),
                        req.errorCount() > 0,
                        req.costAnomaly(),
                        decision.retained(),
                        now);

        UpsertResult result = repository.insertIdempotent(candidate, sample);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        result.created() ? "CREATE_WINDOW" : "REPLAY_WINDOW",
                        result.record().id(),
                        latencyMs,
                        result.created() ? 201 : 200,
                        now));
        return result;
    }

    public TelemetryWindowListResponse listWindows(String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        List<TelemetrySloWindowRecord> items = repository.listByTenant(tenantId);
        int breachedCount =
                (int) items.stream().filter(TelemetrySloWindowRecord::sloBreached).count();
        boolean degraded = isTenantDegraded(tenantId, clock.instant());
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "LIST_WINDOWS",
                        tenantId,
                        latencyMs,
                        200,
                        clock.instant()));
        return new TelemetryWindowListResponse(
                tenantId, items.size(), breachedCount, degraded, items);
    }

    public Optional<TelemetrySloWindowRecord> getWindow(
            String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        Optional<TelemetrySloWindowRecord> found = repository.findByIdAndTenant(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "GET_WINDOW",
                        id,
                        latencyMs,
                        found.isPresent() ? 200 : 404,
                        clock.instant()));
        return found;
    }

    public Optional<TelemetrySloWindowRecord> updateWindow(
            String id, String tenantId, String principalId, UpdateTelemetryWindowRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }
        if (req.observedLatencyMs() < 0
                || req.errorCount() < 0
                || req.requestCount() < 1
                || req.errorCount() > req.requestCount()) {
            throw new IllegalArgumentException("Invalid latency or error/request counts");
        }
        Optional<TelemetrySloWindowRecord> existingOpt = repository.findByIdAndTenant(id, tenantId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        TelemetrySloWindowRecord existing = existingOpt.get();
        Instant now = clock.instant();
        String digestSeed =
                existing.id()
                        + "|"
                        + req.expectedVersion()
                        + "|"
                        + req.observedLatencyMs()
                        + "|"
                        + req.errorCount()
                        + "|"
                        + req.requestCount();
        String sampleHash = PlatformTokenCodec.sha256Hex(digestSeed);
        SamplingDecision decision =
                evaluateAdaptiveSampling(
                        existing.baseSampleRate(),
                        existing.errorRateBudget(),
                        existing.p95LatencyBudgetMs(),
                        req.observedLatencyMs(),
                        req.errorCount(),
                        req.requestCount(),
                        req.costAnomaly(),
                        sampleHash);
        boolean degraded = updateTenantCircuitBreaker(tenantId, decision.sloBreached(), now);

        TelemetrySloWindowRecord updated =
                new TelemetrySloWindowRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.serviceName(),
                        existing.windowMinutes(),
                        existing.errorRateBudget(),
                        existing.p95LatencyBudgetMs(),
                        existing.baseSampleRate(),
                        decision.effectiveSampleRate(),
                        req.observedLatencyMs(),
                        req.errorCount(),
                        req.requestCount(),
                        decision.retained(),
                        decision.reason(),
                        decision.sloBreached(),
                        degraded,
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);

        TelemetrySampleRecord sample =
                new TelemetrySampleRecord(
                        "smp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        existing.id(),
                        tenantId,
                        "trc_" + sampleHash.substring(0, 16),
                        req.observedLatencyMs(),
                        req.errorCount() > 0,
                        req.costAnomaly(),
                        decision.retained(),
                        now);

        Optional<TelemetrySloWindowRecord> saved =
                repository.updateOptimistic(updated, req.expectedVersion(), sample);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "UPDATE_WINDOW",
                        id,
                        latencyMs,
                        saved.isPresent() ? 200 : 404,
                        now));
        return saved;
    }

    public boolean deleteWindow(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "DELETE_WINDOW",
                        id,
                        latencyMs,
                        deleted ? 200 : 404,
                        clock.instant()));
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        return repository.listUsageByTenant(tenantId);
    }

    public Map<String, Object> buildCloudEventEnvelope(TelemetrySloWindowRecord record) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("type", EVENT_TYPE);
        envelope.put("id", "evt_" + record.id());
        envelope.put("source", "/rj-stirling-pdf/r07-telemetry/" + record.tenantId());
        envelope.put("subject", record.serviceName());
        envelope.put("time", record.updatedAt().toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("data", record);
        return envelope;
    }

    public boolean isTenantDegraded(String tenantId, Instant now) {
        Instant openUntil = tenantCircuitOpenUntil.get(tenantId);
        return openUntil != null && openUntil.isAfter(now);
    }

    private record SamplingDecision(
            boolean retained, String reason, double effectiveSampleRate, boolean sloBreached) {}

    private SamplingDecision evaluateAdaptiveSampling(
            double baseSampleRate,
            double errorRateBudget,
            double p95LatencyBudgetMs,
            double observedLatencyMs,
            long errorCount,
            long requestCount,
            boolean costAnomaly,
            String sha256Hex) {
        double errorRate = requestCount > 0 ? ((double) errorCount / (double) requestCount) : 0.0;
        boolean errorBreach = errorCount > 0 && errorRate > errorRateBudget;
        boolean latencyBreach = observedLatencyMs > p95LatencyBudgetMs;
        boolean sloBreached = errorBreach || latencyBreach;

        // Tail-based adaptive sampling: ALWAYS retain 100% of error traces, high-latency traces,
        // or cost anomalies.
        if (errorCount > 0) {
            return new SamplingDecision(true, "TAIL_ERROR_RETAINED_100PCT", 1.0, sloBreached);
        }
        if (latencyBreach) {
            return new SamplingDecision(
                    true, "TAIL_HIGH_LATENCY_RETAINED_100PCT", 1.0, sloBreached);
        }
        if (costAnomaly) {
            return new SamplingDecision(
                    true, "TAIL_COST_ANOMALY_RETAINED_100PCT", 1.0, sloBreached);
        }

        // Head-based deterministic sampling using SHA-256 prefix bucket (0.0 .. 1.0)
        int bucket = Integer.parseInt(sha256Hex.substring(0, 6), 16);
        double normalized = bucket / (double) 0xFFFFFF;
        boolean headRetained = normalized <= baseSampleRate;
        return new SamplingDecision(
                headRetained,
                headRetained ? "HEAD_SAMPLE_RETAINED" : "HEAD_SAMPLE_DROPPED",
                baseSampleRate,
                false);
    }

    private boolean updateTenantCircuitBreaker(String tenantId, boolean sloBreached, Instant now) {
        Deque<Instant> timestamps =
                tenantBreachTimestamps.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            Instant cutoff = now.minus(CB_WINDOW);
            while (!timestamps.isEmpty() && timestamps.peekFirst().isBefore(cutoff)) {
                timestamps.pollFirst();
            }
            if (sloBreached) {
                timestamps.addLast(now);
                if (timestamps.size() >= CB_FAILURE_THRESHOLD) {
                    tenantCircuitOpenUntil.put(tenantId, now.plus(CB_WINDOW));
                }
            }
        }
        return isTenantDegraded(tenantId, now);
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        TokenBucket bucket =
                tenantBuckets.computeIfAbsent(tenantId, k -> new TokenBucket(bucketCapacity, now));
        synchronized (bucket) {
            double elapsedSec =
                    Math.max(0.0, Duration.between(bucket.lastRefill, now).toMillis() / 1000.0);
            bucket.tokens =
                    Math.min(bucketCapacity, bucket.tokens + (elapsedSec * DEFAULT_REFILL_PER_SEC));
            bucket.lastRefill = now;
            if (bucket.tokens < 1.0) {
                throw new RateLimitExceededException(
                        "Tenant telemetry metering rate limit exceeded");
            }
            bucket.tokens -= 1.0;
        }
    }

    private static void validateCreateRequest(CreateTelemetryWindowRequest req) {
        if (req == null || req.serviceName() == null || req.serviceName().isBlank()) {
            throw new IllegalArgumentException("serviceName is required");
        }
        if (req.windowMinutes() < 1 || req.windowMinutes() > 1440) {
            throw new IllegalArgumentException("windowMinutes must be between 1 and 1440");
        }
        if (req.errorRateBudget() < 0.0 || req.errorRateBudget() > 1.0) {
            throw new IllegalArgumentException("errorRateBudget must be between 0.0 and 1.0");
        }
        if (req.p95LatencyBudgetMs() <= 0.0 || req.observedLatencyMs() < 0.0) {
            throw new IllegalArgumentException("Latency budgets and observations must be positive");
        }
        if (req.sampleRate() < 0.0 || req.sampleRate() > 1.0) {
            throw new IllegalArgumentException("sampleRate must be between 0.0 and 1.0");
        }
        if (req.requestCount() < 1
                || req.errorCount() < 0
                || req.errorCount() > req.requestCount()) {
            throw new IllegalArgumentException("Invalid errorCount/requestCount");
        }
    }
}
