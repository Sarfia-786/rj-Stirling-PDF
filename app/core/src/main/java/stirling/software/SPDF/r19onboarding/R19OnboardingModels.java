package stirling.software.SPDF.r19onboarding;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain and API records for R43-F19 (Zero-Friction Importer & Interactive Templates).
 */
public final class R19OnboardingModels {

    private R19OnboardingModels() {}

    public record TemplateStepNode(
            String stepId, String title, List<String> dependsOn, Map<String, Object> config) {

        public TemplateStepNode {
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            config =
                    config == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(config));
        }
    }

    public record CreateOnboardingRequest(
            String templateKey,
            String sourceFormat,
            Integer importedItemCount,
            List<TemplateStepNode> steps,
            Map<String, Object> metadata) {

        public CreateOnboardingRequest {
            steps = steps == null ? List.of() : List.copyOf(steps);
            metadata =
                    metadata == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }
    }

    public record AdvanceStageRequest(
            String targetStage, Long expectedVersion, Integer importedItemCount, String note) {}

    public record OnboardingProgressRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String templateKey,
            String sourceFormat,
            String currentStage,
            List<String> stepOrder,
            String templateSha256,
            int importedItemCount,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {

        public OnboardingProgressRecord {
            stepOrder = stepOrder == null ? List.of() : List.copyOf(stepOrder);
        }
    }

    public record OnboardingEventRecord(
            String eventId,
            String onboardingId,
            String tenantId,
            String eventType,
            String fromStage,
            String toStage,
            String cloudEventJson,
            String actorId,
            Instant occurredAt) {}

    public record UsageLedgerRecord(
            String ledgerId,
            String tenantId,
            String onboardingId,
            String operation,
            String actorId,
            int importedItemCount,
            long latencyMs,
            int httpStatus,
            String correlationId,
            Instant recordedAt) {}
}
