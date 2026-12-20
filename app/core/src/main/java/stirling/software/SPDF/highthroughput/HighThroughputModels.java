package stirling.software.SPDF.highthroughput;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class HighThroughputModels {

    private HighThroughputModels() {}

    public record OpDefinition(
            String opId,
            String category,
            String httpContract,
            String grpcMethod,
            boolean supportsOfflineFallback) {}

    public record DagNode(
            String nodeId, String opId, List<String> dependsOn, Map<String, Object> params) {}

    public record ExecutePipelineRequest(
            String operationId, List<DagNode> dag, String pdfBase64, Map<String, Object> options) {}

    public record CheckpointUpdateRequest(
            long expectedVersion, String targetState, String reason) {}

    public record AuditTransition(
            String id,
            String recordId,
            String tenantId,
            int seqNo,
            String transitionState,
            String prevChecksum,
            String entryChecksum,
            String eventType,
            Instant createdAt) {}

    public record SidecarJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String operationId,
            String state,
            long version,
            List<String> executionOrder,
            Map<String, Object> resultSummary,
            String outputSha256,
            String outputHmac,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant createdAt,
            Instant updatedAt,
            List<AuditTransition> auditTrail) {}

    public record TenantUsageSnapshot(
            String tenantId,
            long totalJobsExecuted,
            long totalDagNodesExecuted,
            long degradedFallbackJobs,
            long totalBytesProcessed,
            boolean degradedModeActive) {}
}
