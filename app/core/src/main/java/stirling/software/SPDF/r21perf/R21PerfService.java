package stirling.software.SPDF.r21perf;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r21perf.R21PerfModels.CreateBenchmarkRequest;
import stirling.software.SPDF.r21perf.R21PerfModels.PerfBenchmarkRecord;
import stirling.software.SPDF.r21perf.R21PerfModels.PerfSampleRecord;
import stirling.software.SPDF.r21perf.R21PerfModels.UpdateBenchmarkRequest;
import stirling.software.SPDF.r21perf.R21PerfModels.UsageLedgerRecord;
import stirling.software.SPDF.r21perf.R21PerfRepository.UpsertResult;

/**
 * Production domain service for R43-F21 Edge Caching, Streaming & Latency Optimization:
 * singleflight request coalescing, SHA-256 ETag generation, 40%+ P95 SLA reduction evaluation,
 * per-tenant rate limiting, and immutable usage ledger.
 */
@Service
public class R21PerfService {

    public static final String EVENT_TYPE =
            "com.signet.r43.edge_caching_streaming_latency_optimization.v1";
    public static final double TARGET_P95_REDUCTION_PCT = 40.0;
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

    private final R21PerfRepository repository;
    private final Clock clock;
    private final int bucketCapacity;
    private final Map<String, TokenBucket> tenantBuckets = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<String>> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public R21PerfService(R21PerfRepository repository) {
        this(repository, Clock.systemUTC(), DEFAULT_BUCKET_CAPACITY);
    }

    public R21PerfService(R21PerfRepository repository, Clock clock, int bucketCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
    }

    /** Singleflight request coalescing: concurrent identical keys share one origin execution. */
    public String coalesce(String tenantId, String cacheKey, Supplier<String> loader) {
        String key = tenantId + "::" + cacheKey;
        CompletableFuture<String> promise = new CompletableFuture<>();
        CompletableFuture<String> existing = inFlight.putIfAbsent(key, promise);
        if (existing != null) {
            return existing.join();
        }
        try {
            String value = loader.get();
            promise.complete(value);
            return value;
        } catch (RuntimeException ex) {
            promise.completeExceptionally(ex);
            throw ex;
        } finally {
            inFlight.remove(key, promise);
        }
    }

    public UpsertResult createBenchmark(
            String tenantId,
            String principalId,
            String idempotencyKey,
            CreateBenchmarkRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        validateCreate(req);

        String effectiveIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto_" + UUID.randomUUID()
                        : idempotencyKey.trim();

        double reductionPct = computeReductionPct(req.baselineP95Ms(), req.observedP95Ms());
        boolean meetsSla = reductionPct >= TARGET_P95_REDUCTION_PCT;
        String status = meetsSla ? "OPTIMIZED" : "DEGRADED";
        String etagSha =
                PlatformTokenCodec.sha256Hex(
                        tenantId + "|" + req.cacheKey().trim() + "|" + req.observedP95Ms());
        String canonicalPayload =
                String.join(
                        "|",
                        req.cacheKey().trim(),
                        req.routePattern().trim(),
                        Integer.toString(req.ttlSeconds()),
                        Long.toString(req.baselineP95Ms()),
                        Long.toString(req.observedP95Ms()));
        String payloadSha256 = PlatformTokenCodec.sha256Hex(canonicalPayload);

        Instant now = clock.instant();
        String id = "prf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        PerfBenchmarkRecord candidate =
                new PerfBenchmarkRecord(
                        id,
                        tenantId,
                        effectiveIdemKey,
                        req.cacheKey().trim(),
                        req.routePattern().trim(),
                        req.ttlSeconds(),
                        req.baselineP95Ms(),
                        req.observedP95Ms(),
                        reductionPct,
                        etagSha,
                        1L,
                        status,
                        !meetsSla,
                        payloadSha256,
                        1L,
                        principalId,
                        now,
                        now);

        PerfSampleRecord sample =
                new PerfSampleRecord(
                        "smp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        id,
                        tenantId,
                        req.observedP95Ms(),
                        meetsSla,
                        now);

        UpsertResult result = repository.insertIdempotent(candidate, sample);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        result.created() ? "CREATE_PERF_BENCH" : "REPLAY_PERF_BENCH",
                        result.record().id(),
                        latencyMs,
                        result.created() ? 201 : 200,
                        now));
        return result;
    }

    public Optional<PerfBenchmarkRecord> updateBenchmark(
            String id, String tenantId, String principalId, UpdateBenchmarkRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }
        if (req.observedP95Ms() < 0 || req.ttlSeconds() < 1 || req.ttlSeconds() > 86_400) {
            throw new IllegalArgumentException("observedP95Ms >= 0 and ttlSeconds in [1, 86400]");
        }
        Optional<PerfBenchmarkRecord> existingOpt = repository.findByIdAndTenant(id, tenantId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        PerfBenchmarkRecord existing = existingOpt.get();
        double reductionPct = computeReductionPct(existing.baselineP95Ms(), req.observedP95Ms());
        boolean meetsSla = reductionPct >= TARGET_P95_REDUCTION_PCT;
        Instant now = clock.instant();
        String newEtag =
                PlatformTokenCodec.sha256Hex(
                        tenantId
                                + "|"
                                + existing.cacheKey()
                                + "|"
                                + req.observedP95Ms()
                                + "|"
                                + (existing.version() + 1L));

        PerfBenchmarkRecord updated =
                new PerfBenchmarkRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.cacheKey(),
                        existing.routePattern(),
                        req.ttlSeconds(),
                        existing.baselineP95Ms(),
                        req.observedP95Ms(),
                        reductionPct,
                        newEtag,
                        existing.coalescedHits() + 1L,
                        meetsSla ? "OPTIMIZED" : "DEGRADED",
                        !meetsSla,
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);

        PerfSampleRecord sample =
                new PerfSampleRecord(
                        "smp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        existing.id(),
                        tenantId,
                        req.observedP95Ms(),
                        meetsSla,
                        now);

        Optional<PerfBenchmarkRecord> saved =
                repository.updateOptimistic(updated, req.expectedVersion(), sample);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "UPDATE_PERF_BENCH",
                        id,
                        latencyMs,
                        saved.isPresent() ? 200 : 404,
                        now));
        return saved;
    }

    public List<PerfBenchmarkRecord> listBenchmarks(String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        List<PerfBenchmarkRecord> items = repository.listByTenant(tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "LIST_PERF_BENCH",
                        tenantId,
                        latencyMs,
                        200,
                        clock.instant()));
        return items;
    }

    public Optional<PerfBenchmarkRecord> getBenchmark(
            String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        Optional<PerfBenchmarkRecord> found = repository.findByIdAndTenant(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "GET_PERF_BENCH",
                        id,
                        latencyMs,
                        found.isPresent() ? 200 : 404,
                        clock.instant()));
        return found;
    }

    public boolean deleteBenchmark(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "DELETE_PERF_BENCH",
                        id,
                        latencyMs,
                        deleted ? 200 : 404,
                        clock.instant()));
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        return repository.listUsageByTenant(tenantId);
    }

    public Map<String, Object> buildCloudEventEnvelope(PerfBenchmarkRecord record) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("type", EVENT_TYPE);
        envelope.put("id", "evt_" + record.id());
        envelope.put("source", "/rj-stirling-pdf/perf-cache/" + record.tenantId());
        envelope.put("subject", record.cacheKey());
        envelope.put("time", record.updatedAt().toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("data", record);
        return envelope;
    }

    private static double computeReductionPct(long baselineMs, long observedMs) {
        if (baselineMs <= 0) {
            return 0.0;
        }
        return Math.round(((baselineMs - observedMs) * 10000.0) / baselineMs) / 100.0;
    }

    private static void validateCreate(CreateBenchmarkRequest req) {
        if (req == null || req.cacheKey() == null || req.cacheKey().isBlank()) {
            throw new IllegalArgumentException("cacheKey is required");
        }
        if (req.routePattern() == null || req.routePattern().isBlank()) {
            throw new IllegalArgumentException("routePattern is required");
        }
        if (req.ttlSeconds() < 1 || req.ttlSeconds() > 86_400) {
            throw new IllegalArgumentException("ttlSeconds must be between 1 and 86400");
        }
        if (req.baselineP95Ms() <= 0 || req.observedP95Ms() < 0) {
            throw new IllegalArgumentException("baselineP95Ms > 0 and observedP95Ms >= 0 required");
        }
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
                throw new RateLimitExceededException("Tenant perf benchmark rate limit exceeded");
            }
            bucket.tokens -= 1.0;
        }
    }
}
