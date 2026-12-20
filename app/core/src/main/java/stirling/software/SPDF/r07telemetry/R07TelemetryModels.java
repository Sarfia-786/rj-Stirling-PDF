package stirling.software.SPDF.r07telemetry;

import java.time.Instant;
import java.util.List;

/** Immutable domain models for R43-F11 R07 Telemetry, Error & Usage Metering Hook. */
public final class R07TelemetryModels {

    private R07TelemetryModels() {}

    public record CreateTelemetryWindowRequest(
            String serviceName,
            int windowMinutes,
            double errorRateBudget,
            double p95LatencyBudgetMs,
            double sampleRate,
            double observedLatencyMs,
            long errorCount,
            long requestCount,
            boolean costAnomaly) {}

    public record UpdateTelemetryWindowRequest(
            long expectedVersion,
            double observedLatencyMs,
            long errorCount,
            long requestCount,
            boolean costAnomaly) {}

    public record TelemetrySloWindowRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String serviceName,
            int windowMinutes,
            double errorRateBudget,
            double p95LatencyBudgetMs,
            double baseSampleRate,
            double effectiveSampleRate,
            double observedLatencyMs,
            long errorCount,
            long requestCount,
            boolean traceRetained,
            String retentionReason,
            boolean sloBreached,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record TelemetrySampleRecord(
            String sampleId,
            String windowId,
            String tenantId,
            String traceId,
            double latencyMs,
            boolean error,
            boolean costAnomaly,
            boolean retained,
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

    public record TelemetryWindowListResponse(
            String tenantId,
            int totalCount,
            int breachedCount,
            boolean tenantDegradedMode,
            List<TelemetrySloWindowRecord> items) {}
}
