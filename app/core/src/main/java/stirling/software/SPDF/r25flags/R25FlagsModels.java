package stirling.software.SPDF.r25flags;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models and request/response records for R43-F25 (R16 Feature Flags & Controlled
 * Rollout SDK).
 */
public final class R25FlagsModels {

    private R25FlagsModels() {}

    public record CreateFlagRequest(
            String flagKey,
            String description,
            Boolean enabled,
            Double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt) {}

    public record UpdateFlagRequest(
            String description,
            Boolean enabled,
            Double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt,
            Long expectedVersion) {}

    public record EvaluateFlagRequest(String subjectId, Map<String, String> targetingAttributes) {}

    public record FeatureFlagRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String flagKey,
            String description,
            boolean enabled,
            double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record FlagEvaluationResult(
            String evaluationId,
            String flagId,
            String tenantId,
            String flagKey,
            String subjectId,
            double bucket,
            boolean matched,
            String variant,
            String reason,
            Map<String, String> targetingAttributes,
            String evaluatedBy,
            Instant evaluatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String flagId,
            String flagKey,
            String action,
            String actorId,
            long units,
            Map<String, Object> metadata,
            Instant recordedAt) {}

    public record CreateFlagOutcome(FeatureFlagRecord flag, boolean replayed) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {}
}
