package stirling.software.SPDF.r22rebac;

import java.time.Instant;
import java.util.List;

/** Immutable domain records for Feature R43-F09 (R22 Authzed ReBAC & Tenant Isolation). */
public final class R22RebacModels {

    private R22RebacModels() {}

    public record RebacTuple(
            String tenantId,
            String objectType,
            String objectId,
            String relation,
            String subjectId,
            Instant createdAt) {}

    public record WriteTupleRequest(
            String objectType, String objectId, String relation, String subjectId) {}

    public record CheckPermissionRequest(
            String idempotencyKey,
            String objectType,
            String objectId,
            String relation,
            String subjectId,
            String zedToken) {}

    public record ResolveIncidentRequest(
            long expectedVersion, String state, String resolutionNote) {}

    public record DegradedModeRequest(boolean enabled, String reason) {}

    public record RebacAuditTransition(
            String auditId,
            String incidentId,
            String tenantId,
            String fromState,
            String toState,
            String actorId,
            String eventType,
            String reason,
            String previousChecksum,
            String entryChecksum,
            Instant occurredAt) {}

    public record RebacDecisionRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String objectType,
            String objectId,
            String relation,
            String subjectId,
            boolean allowed,
            String zedToken,
            int tokensRemaining,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant createdAt,
            Instant updatedAt,
            List<RebacAuditTransition> auditTrail) {

        public RebacDecisionRecord {
            auditTrail = auditTrail == null ? List.of() : List.copyOf(auditTrail);
        }

        public RebacDecisionRecord withAuditTrail(List<RebacAuditTransition> trail) {
            return new RebacDecisionRecord(
                    id,
                    tenantId,
                    idempotencyKey,
                    payloadSha256,
                    state,
                    version,
                    objectType,
                    objectId,
                    relation,
                    subjectId,
                    allowed,
                    zedToken,
                    tokensRemaining,
                    auditChecksum,
                    degradedFallbackUsed,
                    latencyMs,
                    createdAt,
                    updatedAt,
                    trail);
        }
    }

    public record RebacTenantUsage(
            String tenantId,
            long totalChecks,
            long allowedChecks,
            long deniedChecks,
            long activeTuples,
            long resolvedRecords,
            long deletedRecords,
            int tokensRemaining,
            int bucketCapacity,
            boolean degradedMode,
            Instant measuredAt) {}
}
