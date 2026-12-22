package stirling.software.SPDF.airgapped;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Immutable domain records and typed domain exceptions for Air-Gapped Enterprise Keycloak/ReBAC
 * capability isolation, DAG scheduling, and hash-chained auditing.
 */
public final class AirGappedKeycloakModels {

    private AirGappedKeycloakModels() {}

    public record CapabilityGrant(
            String capabilityId,
            String resourceType,
            String relation,
            Set<String> allowedRoles,
            boolean offlineDeterministic) {
        public CapabilityGrant {
            allowedRoles = allowedRoles == null ? Set.of() : Set.copyOf(allowedRoles);
        }
    }

    public record PluginManifest(
            String pluginId,
            String name,
            String abiVersion,
            List<String> dependsOn,
            List<CapabilityGrant> capabilities,
            List<String> configuredEndpoints) {
        public PluginManifest {
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
            configuredEndpoints =
                    configuredEndpoints == null ? List.of() : List.copyOf(configuredEndpoints);
        }
    }

    public record ProvisionRealmRequest(
            String tenantId,
            String idempotencyKey,
            String realmName,
            String abiVersion,
            boolean airGappedMode,
            List<PluginManifest> plugins,
            String expectedPolicyDigest) {
        public ProvisionRealmRequest {
            plugins = plugins == null ? List.of() : List.copyOf(plugins);
        }
    }

    public record LifecycleHookRequest(
            String targetState, Long expectedVersion, String reason, String abiVersion) {}

    public record AirGappedAuditTransition(
            String id,
            String policyId,
            String tenantId,
            int sequenceNum,
            String fromState,
            String toState,
            String actorId,
            String eventType,
            String reason,
            String prevChecksum,
            String checksum,
            Instant occurredAt) {}

    public record AirGappedPolicyRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String realmName,
            String abiVersion,
            String policyDigest,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            List<PluginManifest> plugins,
            List<String> topologicalOrder,
            List<AirGappedAuditTransition> auditTrail,
            Instant createdAt,
            Instant updatedAt) {
        public AirGappedPolicyRecord {
            plugins = plugins == null ? List.of() : List.copyOf(plugins);
            topologicalOrder = topologicalOrder == null ? List.of() : List.copyOf(topologicalOrder);
            auditTrail = auditTrail == null ? List.of() : List.copyOf(auditTrail);
        }
    }

    public record AirGappedTenantUsage(
            String tenantId,
            long activePolicies,
            long totalProvisions,
            long idempotentReplays,
            long degradedEvaluations,
            long deletedPolicies,
            long totalAuditTransitions,
            Instant measuredAt) {}

    public record ProvisionOutcome(AirGappedPolicyRecord policy, boolean replayed) {}

    public record DegradedModeRequest(String tenantId, boolean enabled) {}

    public static final class PolicyConflictException extends RuntimeException {
        private final String errorCode;

        public PolicyConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class PolicyNotFoundException extends RuntimeException {
        private final String errorCode;

        public PolicyNotFoundException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }
}
