package stirling.software.SPDF.r35agent;

import java.time.Instant;
import java.util.Map;

public final class R35AgentModels {

    private R35AgentModels() {}

    public record CreateAgentRequest(
            String agentName,
            String goalPrompt,
            Integer maxIterations,
            Double targetLatencyMs,
            Double baselineLatencyMs) {}

    public record UpdateAgentRequest(
            Long expectedVersion, String status, Double observedLatencyMs) {}

    public record DomainAgentRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String agentName,
            String goalPrompt,
            int maxIterations,
            double targetLatencyMs,
            double baselineLatencyMs,
            double observedLatencyMs,
            double improvementPct,
            boolean degradedMode,
            String status,
            String planSha256,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String ledgerId,
            String tenantId,
            String agentId,
            String action,
            int units,
            String actor,
            Instant recordedAt) {}

    public record CreateAgentOutcome(DomainAgentRecord record, boolean replay) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String tenantid,
            String time,
            Map<String, Object> data) {}
}
