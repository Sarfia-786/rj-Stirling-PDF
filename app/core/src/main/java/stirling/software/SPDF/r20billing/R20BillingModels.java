package stirling.software.SPDF.r20billing;

import java.time.Instant;
import java.util.Map;

/**
 * Immutable domain and transport models for R43-F20 Stripe/Usage Metering &amp; Self-Serve Billing.
 */
public final class R20BillingModels {

    private R20BillingModels() {}

    public record CreateEntitlementRequest(
            String planTier,
            String billingPeriod,
            Long monthlyQuotaUnits,
            Boolean hardCapEnabled,
            String stripeCustomerRef,
            String idempotencyKey) {}

    public record RecordMeterUsageRequest(
            String metricName, String windowBucket, long unitsDelta, long expectedVersion) {}

    public record WebhookVerifyRequest(
            String payload, String signatureHeader, Long toleranceSeconds) {}

    public record BillingEntitlementRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String planTier,
            String billingPeriod,
            long monthlyQuotaUnits,
            long consumedUnits,
            long overageUnits,
            boolean hardCapEnabled,
            String entitlementStatus,
            String stripeCustomerRef,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record MeterEventRecord(
            String id,
            String entitlementId,
            String tenantId,
            String metricName,
            String windowBucket,
            long unitsDelta,
            long overageDelta,
            String recordedBy,
            Instant recordedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String entitlementId,
            String eventType,
            String cloudEventType,
            String actorId,
            long unitsDelta,
            String payloadJson,
            String correlationId,
            Instant recordedAt) {}

    public record CreateEntitlementOutcome(BillingEntitlementRecord record, boolean replayed) {}

    public record MeterUsageOutcome(
            BillingEntitlementRecord entitlement,
            MeterEventRecord meterEvent,
            Map<String, Long> windowedTotals) {}

    public record WebhookVerificationOutcome(
            boolean valid, long timestampEpochSeconds, String reason, String correlationId) {}
}
