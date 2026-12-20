package stirling.software.SPDF.r21perf;

import java.time.Instant;

/** Immutable domain models for R43-F21 Edge Caching, Streaming & Latency Optimization. */
public final class R21PerfModels {

    private R21PerfModels() {}

    public record CreateBenchmarkRequest(
            String cacheKey,
            String routePattern,
            int ttlSeconds,
            long baselineP95Ms,
            long observedP95Ms) {}

    public record UpdateBenchmarkRequest(
            long expectedVersion, long observedP95Ms, int ttlSeconds) {}

    public record PerfBenchmarkRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String cacheKey,
            String routePattern,
            int ttlSeconds,
            long baselineP95Ms,
            long observedP95Ms,
            double reductionPct,
            String etagSha256,
            long coalescedHits,
            String status,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record PerfSampleRecord(
            String sampleId,
            String benchmarkId,
            String tenantId,
            long observedP95Ms,
            boolean cacheHit,
            Instant recordedAt) {}

    public record UsageLedgerRecord(
            String usageId,
            String tenantId,
            String principalId,
            String operation,
            String resourceId,
            long serverLatencyMs,
            int statusCode,
            Instant recordedAt) {}
}
