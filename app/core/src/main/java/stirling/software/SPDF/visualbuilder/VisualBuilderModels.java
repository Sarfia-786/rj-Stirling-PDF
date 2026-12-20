package stirling.software.SPDF.visualbuilder;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable domain and transport models for Feature R43-F03 (Visual Drag-and-Drop Pipeline
 * Builder).
 */
public final class VisualBuilderModels {

    private VisualBuilderModels() {}

    public record PipelineNode(
            String nodeId, String operation, Map<String, Object> config, double x, double y) {
        public PipelineNode {
            nodeId = nodeId == null ? "" : nodeId.trim();
            operation = operation == null ? "" : operation.trim();
            config = copyMap(config);
        }
    }

    public record PipelineEdge(
            String edgeId, String sourceNodeId, String targetNodeId, String condition) {
        public PipelineEdge {
            edgeId = edgeId == null ? "" : edgeId.trim();
            sourceNodeId = sourceNodeId == null ? "" : sourceNodeId.trim();
            targetNodeId = targetNodeId == null ? "" : targetNodeId.trim();
            condition = condition == null ? "" : condition.trim();
        }
    }

    public record PipelineDelta(
            String deltaId,
            long lamportClock,
            String opType,
            PipelineNode node,
            PipelineEdge edge,
            String targetId) {
        public PipelineDelta {
            deltaId = deltaId == null ? "" : deltaId.trim();
            opType = opType == null ? "" : opType.trim().toUpperCase(Locale.ROOT);
            targetId = targetId == null ? "" : targetId.trim();
        }
    }

    public record CreatePipelineRequest(
            String name,
            List<PipelineNode> nodes,
            List<PipelineEdge> edges,
            Map<String, Object> metadata) {
        public CreatePipelineRequest {
            name = name == null ? "" : name.trim();
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
            metadata = copyMap(metadata);
        }
    }

    public record ApplyDeltaRequest(Long expectedVersion, List<PipelineDelta> deltas) {
        public ApplyDeltaRequest {
            deltas = deltas == null ? List.of() : List.copyOf(deltas);
        }
    }

    public record CompactPipelineRequest(Long expectedVersion) {}

    public record DegradedModeRequest(boolean enabled) {}

    public record DegradedModeResponse(
            String tenantId, boolean degradedModeEnabled, Instant updatedAt) {}

    public record PipelineDag(
            String name,
            List<PipelineNode> nodes,
            List<PipelineEdge> edges,
            Map<String, Object> metadata) {
        public PipelineDag {
            name = name == null ? "" : name.trim();
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
            metadata = copyMap(metadata);
        }
    }

    public record PipelineRecord(
            String id,
            String tenantId,
            String name,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            long lamportClock,
            List<PipelineNode> nodes,
            List<PipelineEdge> edges,
            String snapshotJson,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant createdAt,
            Instant updatedAt) {
        public PipelineRecord {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
        }
    }

    public record PipelineAuditEntry(
            String id,
            String recordId,
            String tenantId,
            long seqNo,
            String transitionState,
            String prevChecksum,
            String entryChecksum,
            Instant createdAt) {}

    public record PipelineErrorResponse(
            String code,
            String message,
            boolean retryable,
            boolean degradedFallbackUsed,
            String correlationId,
            Instant timestamp) {}

    public record PipelineUsageSummary(
            String tenantId,
            long totalPipelinesCreated,
            long activePipelines,
            long totalDeltasApplied,
            long totalCompactions,
            long totalDeletes,
            long totalDegradedFallbacks,
            long totalAuditEntries,
            boolean degradedModeActive,
            Instant measuredAt) {}

    public record PipelineEventEnvelope(
            String eventType,
            String eventId,
            String tenantId,
            String pipelineId,
            long version,
            long lamportClock,
            String state,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant occurredAt) {}

    public record StoredPipelineRow(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            long lamportClock,
            String dagJson,
            String snapshotJson,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant deletedAt,
            Instant createdAt,
            Instant updatedAt) {}

    private static Map<String, Object> copyMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
