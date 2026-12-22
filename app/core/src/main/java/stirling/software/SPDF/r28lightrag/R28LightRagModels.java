package stirling.software.SPDF.r28lightrag;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class R28LightRagModels {

    private R28LightRagModels() {}

    public record GraphEdge(String from, String to) {}

    public record CreateLightRagRequest(
            String graphName,
            String entitySeed,
            Integer maxHops,
            String contextQuery,
            List<GraphEdge> edges) {}

    public record UpdateLightRagRequest(Long expectedVersion, Integer maxHops, String status) {}

    public record LightRagContextRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String graphName,
            String entitySeed,
            int maxHops,
            String contextQuery,
            List<GraphEdge> edges,
            String subgraphSha256,
            List<String> reachableNodes,
            String status,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String ledgerId,
            String tenantId,
            String contextId,
            String action,
            int units,
            String actor,
            Instant recordedAt) {}

    public record CreateLightRagOutcome(LightRagContextRecord record, boolean replay) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String tenantid,
            String time,
            Map<String, Object> data) {}
}
