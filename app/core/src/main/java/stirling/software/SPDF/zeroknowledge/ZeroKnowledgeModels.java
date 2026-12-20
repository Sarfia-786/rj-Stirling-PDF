package stirling.software.SPDF.zeroknowledge;

import java.time.Instant;
import java.util.List;

public final class ZeroKnowledgeModels {

    private ZeroKnowledgeModels() {}

    public record RamProcessRequest(
            String pdfBase64,
            String webhookTarget,
            boolean simulateWebhookFailure,
            int attemptNumber) {}

    public record UpdateSessionStateRequest(
            long expectedVersion, String targetState, String reason) {}

    public record ZeroKnowledgeAuditTransition(
            String id,
            String recordId,
            String tenantId,
            int seqNo,
            String transitionState,
            String prevChecksum,
            String entryChecksum,
            String eventType,
            Instant createdAt) {}

    public record ZeroKnowledgeRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String plaintextSha256,
            String ciphertextSha256,
            String ivHex,
            String cipherAlgorithm,
            long zeroizedBytes,
            String webhookTarget,
            String webhookStatus,
            long backoffMs,
            String circuitState,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant createdAt,
            Instant updatedAt,
            List<ZeroKnowledgeAuditTransition> auditTrail) {}

    public record ZeroKnowledgeTenantUsage(
            String tenantId,
            long totalSessionsProcessed,
            long totalZeroizedBytes,
            long webhookDeliveriesQueued,
            long circuitBreakerTrips,
            boolean degradedModeActive) {}
}
