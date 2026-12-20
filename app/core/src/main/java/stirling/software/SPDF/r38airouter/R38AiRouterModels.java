package stirling.software.SPDF.r38airouter;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for the R38 Unified AI Router and DLP Guardrails feature. */
public final class R38AiRouterModels {

    private R38AiRouterModels() {}

    public record ModelCandidate(
            String modelId,
            String provider,
            double costPer1kTokensUsd,
            int expectedLatencyMs,
            double qualityScore,
            boolean localFallbackCapable) {}

    public record DlpViolation(
            String ruleId,
            String category,
            String severity,
            int startIndex,
            int endIndex,
            String maskedMatch) {}

    public record RoutePromptRequest(
            String prompt,
            String idempotencyKey,
            String dlpMode,
            Double maxCostUsd,
            Integer maxLatencyMs,
            Double minQualityScore,
            Integer estimatedTokens,
            List<ModelCandidate> candidates) {}

    public record UpdateTraceStateRequest(String nextState, Long expectedVersion, String reason) {}

    public record AiRoutingTraceRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String selectedModel,
            String provider,
            double estimatedCostUsd,
            int estimatedLatencyMs,
            double qualityScore,
            boolean dlpBlocked,
            int dlpFindingsCount,
            String dlpMode,
            String sanitizedPrompt,
            List<DlpViolation> dlpFindings,
            String routingReceiptHmac,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            String createdBy,
            Instant createdAt,
            Instant updatedAt,
            String eventType) {

        public AiRoutingTraceRecord {
            dlpFindings = dlpFindings == null ? List.of() : List.copyOf(dlpFindings);
        }
    }

    public record AiRoutingAuditTransition(
            String id,
            String traceId,
            String tenantId,
            int sequenceNo,
            String previousState,
            String newState,
            String actorId,
            String reason,
            String previousHash,
            String entryHash,
            Instant occurredAt) {}

    public record AiRouterTenantUsage(
            String tenantId,
            long totalRoutes,
            long activeRoutes,
            long blockedRoutes,
            long degradedRoutes,
            long totalDlpFindings,
            double totalEstimatedCostUsd,
            double averageLatencyMs,
            Map<String, Long> routesByModel,
            Instant computedAt) {

        public AiRouterTenantUsage {
            routesByModel = routesByModel == null ? Map.of() : Map.copyOf(routesByModel);
        }
    }

    public record DegradedModeRequest(boolean enabled, String reason) {}

    public record DegradedModeResponse(
            String tenantId,
            boolean degradedModeEnabled,
            String fallbackModel,
            String updatedBy,
            Instant updatedAt) {}
}
