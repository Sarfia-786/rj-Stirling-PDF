package stirling.software.SPDF.r12mcp;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F12 Typed MCP Server & Tool-Schema Contract. */
public final class R12McpModels {

    private R12McpModels() {}

    public record ToolChainStep(String stepId, String toolName, List<String> dependsOn) {}

    public record InvokeToolRequest(
            String toolName,
            String schemaVersion,
            Map<String, Object> parameters,
            boolean requiresApproval,
            List<ToolChainStep> toolChain) {}

    public record ApprovalDecisionRequest(long expectedVersion, String decision, String reason) {}

    public record McpToolInvocationRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String toolName,
            String schemaVersion,
            Map<String, Object> parameters,
            String payloadSha256,
            String capabilityTokenHmac,
            boolean requiresApproval,
            String approvalStatus,
            String approvedBy,
            String decisionReason,
            List<String> executionOrder,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record ApprovalAuditRecord(
            String auditId,
            String invocationId,
            String tenantId,
            String actorId,
            String fromStatus,
            String toStatus,
            String reason,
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

    public record ToolSchemaDefinition(
            String toolName,
            String schemaVersion,
            List<String> requiredParameters,
            boolean highRiskRequiresApproval) {}
}
