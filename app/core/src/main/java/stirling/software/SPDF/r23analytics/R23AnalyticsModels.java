package stirling.software.SPDF.r23analytics;

import java.time.Instant;

/** Immutable domain models for R43-F23 R37 Embedded Analytics & Executive Dashboards. */
public final class R23AnalyticsModels {

    private R23AnalyticsModels() {}

    public record CreateScheduleRequest(
            String dashboardKey,
            String title,
            String cronSchedule,
            int widgetCount,
            int ttlMinutes) {}

    public record UpdateScheduleRequest(long expectedVersion, String cronSchedule, String status) {}

    public record MintEmbedTokenRequest(String subjectId, int ttlMinutes) {}

    public record ReportScheduleRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String dashboardKey,
            String title,
            String cronSchedule,
            int widgetCount,
            int ttlMinutes,
            String status,
            String lastEmbedJti,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record MintedEmbedToken(
            String jti,
            String scheduleId,
            String tenantId,
            String subjectId,
            String jwt,
            Instant expiresAt) {}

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
