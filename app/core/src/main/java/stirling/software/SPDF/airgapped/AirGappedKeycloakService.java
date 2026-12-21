package stirling.software.SPDF.airgapped;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedAuditTransition;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedPolicyRecord;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedTenantUsage;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.CapabilityGrant;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.LifecycleHookRequest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PluginManifest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PolicyNotFoundException;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.ProvisionOutcome;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.ProvisionRealmRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Domain service for Air-Gapped Enterprise Keycloak/ReBAC capability isolation, versioned ABI
 * lenses (v1, v2), DAG plugin scheduling, SHA-256 audit hash chaining, HMAC-SHA256 policy digests,
 * and per-tenant offline degraded-mode fallback.
 */
@Service
public class AirGappedKeycloakService {

    public static final String EVENT_TYPE =
            "com.signet.r43.air_gapped_enterprise_keycloak_rebac.v1";

    static final class PolicyKeyUnavailableException extends RuntimeException {
        PolicyKeyUnavailableException() {
            super("Configure the shared air-gapped policy key before provisioning or activation.");
        }
    }

    public static final Set<String> SUPPORTED_ABI_VERSIONS = Set.of("v1", "v2");

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final Set<String> ALLOWED_LOCAL_SCHEMES =
            Set.of("local", "unix", "isolate", "inproc", "mem");
    private static final Map<String, Set<String>> ALLOWED_TRANSITIONS =
            Map.of(
                    "PROVISIONED", Set.of("ACTIVE", "SUSPENDED", "DRAINING", "REVOKED"),
                    "ACTIVE", Set.of("SUSPENDED", "DRAINING", "REVOKED"),
                    "SUSPENDED", Set.of("ACTIVE", "DRAINING", "REVOKED"),
                    "DRAINING", Set.of("REVOKED"),
                    "REVOKED", Set.of());

    private static final class TenantCounters {
        final AtomicLong totalProvisions = new AtomicLong();
        final AtomicLong idempotentReplays = new AtomicLong();
        final AtomicLong degradedEvaluations = new AtomicLong();
        final AtomicLong deletedPolicies = new AtomicLong();
        final AtomicLong totalAuditTransitions = new AtomicLong();
    }

    private final AirGappedKeycloakRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final Clock clock;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, TenantCounters> usageByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public AirGappedKeycloakService(
            AirGappedKeycloakRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.airgapped.policy.hmac-secret:}") String configuredHmacSecret) {
        this(repository, objectMapper, resolveSecretBytes(configuredHmacSecret), Clock.systemUTC());
    }

    public AirGappedKeycloakService(
            AirGappedKeycloakRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey != null && hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey == null ? null : hmacKey.clone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ProvisionOutcome provisionPolicy(
            String authenticatedTenantId, String actorId, ProvisionRealmRequest request) {
        long startNanos = System.nanoTime();
        requirePolicyKey();
        Objects.requireNonNull(request, "Provision request must not be null");

        String tenantId = requireNonBlank(authenticatedTenantId, "tenantId");
        String idempotencyKey = requireNonBlank(request.idempotencyKey(), "idempotencyKey");
        if (idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("Idempotency key must be at most 128 characters");
        }
        String realmName = requireNonBlank(request.realmName(), "realmName");
        String abiVersion = normalizeAndValidateAbiVersion(request.abiVersion());

        if (request.plugins() == null || request.plugins().isEmpty()) {
            throw new IllegalArgumentException("At least one plugin manifest is required");
        }

        List<PluginManifest> normalizedPlugins =
                applyAbiLens(request.plugins(), abiVersion, request.airGappedMode());
        List<String> topologicalOrder = validateCapabilityDag(normalizedPlugins);

        boolean degraded = degradedTenants.contains(tenantId);
        if (degraded) {
            if (!request.airGappedMode()) {
                throw new IllegalArgumentException(
                        "Degraded policy provisioning requires air-gapped mode");
            }
            verifyOfflineRebacDeterminism(normalizedPlugins);
        }

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        realmName,
                        abiVersion,
                        request.airGappedMode(),
                        normalizedPlugins,
                        topologicalOrder);
        String policyDigest =
                computePolicyDigest(
                        tenantId,
                        realmName,
                        abiVersion,
                        request.airGappedMode(),
                        normalizedPlugins,
                        topologicalOrder);

        if (request.expectedPolicyDigest() != null && !request.expectedPolicyDigest().isBlank()) {
            if (!constantTimeHexEquals(policyDigest, request.expectedPolicyDigest().trim())) {
                throw new IllegalArgumentException(
                        "Provided expectedPolicyDigest does not match computed HMAC-SHA256 digest");
            }
        }

        Instant now = clock.instant();
        String policyId = "pol_f08_" + UUID.randomUUID().toString().replace("-", "");
        String genesisChecksum = sha256Hex("genesis:" + tenantId + ":" + policyId);
        String reason =
                degraded
                        ? "Provisioned under deterministic offline ReBAC degraded-mode fallback"
                        : "Initial air-gapped Keycloak realm and ReBAC capability DAG provision";
        String initialState = "PROVISIONED";
        String firstChecksum =
                computeTransitionChecksum(
                        genesisChecksum,
                        policyId,
                        1,
                        "NONE",
                        initialState,
                        actorId,
                        EVENT_TYPE,
                        reason);

        AirGappedAuditTransition initialTransition =
                new AirGappedAuditTransition(
                        "aud_f08_" + UUID.randomUUID().toString().replace("-", ""),
                        policyId,
                        tenantId,
                        1,
                        "NONE",
                        initialState,
                        actorId,
                        EVENT_TYPE,
                        reason,
                        genesisChecksum,
                        firstChecksum,
                        now);

        long latencyMs = elapsedMillis(startNanos);

        AirGappedPolicyRecord candidate =
                new AirGappedPolicyRecord(
                        policyId,
                        tenantId,
                        idempotencyKey,
                        payloadSha256,
                        initialState,
                        1L,
                        realmName,
                        abiVersion,
                        policyDigest,
                        firstChecksum,
                        degraded,
                        latencyMs,
                        normalizedPlugins,
                        topologicalOrder,
                        List.of(initialTransition),
                        now,
                        now);

        ProvisionOutcome outcome = repository.saveIdempotent(candidate);
        TenantCounters counters = countersFor(tenantId);
        if (outcome.replayed()) {
            counters.idempotentReplays.incrementAndGet();
        } else {
            counters.totalProvisions.incrementAndGet();
            counters.totalAuditTransitions.incrementAndGet();
            if (degraded) {
                counters.degradedEvaluations.incrementAndGet();
            }
        }
        return outcome;
    }

    public AirGappedPolicyRecord getPolicy(String authenticatedTenantId, String policyId) {
        return repository
                .findById(authenticatedTenantId, policyId)
                .orElseThrow(
                        () ->
                                new PolicyNotFoundException(
                                        AirGappedKeycloakRepository.CODE_POLICY_NOT_FOUND,
                                        "Policy not found: " + policyId));
    }

    public AirGappedPolicyRecord transitionLifecycle(
            String authenticatedTenantId,
            String actorId,
            String policyId,
            LifecycleHookRequest request) {
        long startNanos = System.nanoTime();
        Objects.requireNonNull(request, "Lifecycle hook request must not be null");
        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new IllegalArgumentException(
                    "expectedVersion is required and must be >= 1 for optimistic locking");
        }

        String targetState =
                requireNonBlank(request.targetState(), "targetState").toUpperCase(Locale.ROOT);
        AirGappedPolicyRecord current = getPolicy(authenticatedTenantId, policyId);

        Set<String> allowedTargets = ALLOWED_TRANSITIONS.getOrDefault(current.state(), Set.of());
        if (!allowedTargets.contains(targetState)) {
            throw new IllegalArgumentException(
                    "Invalid lifecycle transition from " + current.state() + " to " + targetState);
        }

        String nextAbiVersion =
                request.abiVersion() == null || request.abiVersion().isBlank()
                        ? current.abiVersion()
                        : normalizeAndValidateAbiVersion(request.abiVersion());

        boolean degraded = degradedTenants.contains(authenticatedTenantId);
        if ("ACTIVE".equals(targetState) || !nextAbiVersion.equals(current.abiVersion())) {
            requirePolicyKey();
        }
        if (degraded && "ACTIVE".equals(targetState)) {
            verifyOfflineRebacDeterminism(current.plugins());
        }
        String reason =
                request.reason() == null || request.reason().isBlank()
                        ? "Lifecycle transition to " + targetState
                        : request.reason().trim();

        int nextSeq = current.auditTrail().size() + 1;
        String prevChecksum = current.auditChecksum();
        String nextChecksum =
                computeTransitionChecksum(
                        prevChecksum,
                        current.id(),
                        nextSeq,
                        current.state(),
                        targetState,
                        actorId,
                        EVENT_TYPE,
                        reason);
        Instant now = clock.instant();

        AirGappedAuditTransition transition =
                new AirGappedAuditTransition(
                        "aud_f08_" + UUID.randomUUID().toString().replace("-", ""),
                        current.id(),
                        authenticatedTenantId,
                        nextSeq,
                        current.state(),
                        targetState,
                        actorId,
                        EVENT_TYPE,
                        reason,
                        prevChecksum,
                        nextChecksum,
                        now);

        List<AirGappedAuditTransition> updatedTrail = new ArrayList<>(current.auditTrail());
        updatedTrail.add(transition);

        String updatedPolicyDigest =
                nextAbiVersion.equals(current.abiVersion())
                        ? current.policyDigest()
                        : computePolicyDigest(
                                current.tenantId(),
                                current.realmName(),
                                nextAbiVersion,
                                true,
                                current.plugins(),
                                current.topologicalOrder());

        long latencyMs = elapsedMillis(startNanos);

        AirGappedPolicyRecord updated =
                new AirGappedPolicyRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.payloadSha256(),
                        targetState,
                        current.version() + 1L,
                        current.realmName(),
                        nextAbiVersion,
                        updatedPolicyDigest,
                        nextChecksum,
                        degraded,
                        latencyMs,
                        current.plugins(),
                        current.topologicalOrder(),
                        updatedTrail,
                        current.createdAt(),
                        now);

        AirGappedPolicyRecord saved =
                repository.updateWithOptimisticLock(updated, transition, request.expectedVersion());
        TenantCounters counters = countersFor(authenticatedTenantId);
        counters.totalAuditTransitions.incrementAndGet();
        if (degraded) {
            counters.degradedEvaluations.incrementAndGet();
        }
        return saved;
    }

    public boolean deletePolicy(String authenticatedTenantId, String policyId) {
        boolean deleted = repository.deleteCascade(authenticatedTenantId, policyId);
        if (deleted) {
            countersFor(authenticatedTenantId).deletedPolicies.incrementAndGet();
        }
        return deleted;
    }

    public void setDegradedMode(String tenantId, boolean enabled) {
        String cleanTenant = requireNonBlank(tenantId, "tenantId");
        if (enabled) {
            degradedTenants.add(cleanTenant);
        } else {
            degradedTenants.remove(cleanTenant);
        }
    }

    public boolean isDegradedMode(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId);
    }

    public AirGappedTenantUsage getUsage(String tenantId) {
        String cleanTenant = requireNonBlank(tenantId, "tenantId");
        TenantCounters counters = countersFor(cleanTenant);
        long activeCount = repository.countActivePolicies(cleanTenant);
        return new AirGappedTenantUsage(
                cleanTenant,
                activeCount,
                counters.totalProvisions.get(),
                counters.idempotentReplays.get(),
                counters.degradedEvaluations.get(),
                counters.deletedPolicies.get(),
                counters.totalAuditTransitions.get(),
                clock.instant());
    }

    public boolean verifyPolicyDigest(AirGappedPolicyRecord record, String candidateDigestHex) {
        if (hmacKey == null
                || record == null
                || candidateDigestHex == null
                || candidateDigestHex.isBlank()) {
            return false;
        }
        String recomputed =
                computePolicyDigest(
                        record.tenantId(),
                        record.realmName(),
                        record.abiVersion(),
                        true,
                        record.plugins(),
                        record.topologicalOrder());
        return constantTimeHexEquals(recomputed, candidateDigestHex.trim())
                && constantTimeHexEquals(recomputed, record.policyDigest());
    }

    public boolean verifyAuditChain(AirGappedPolicyRecord record) {
        if (record == null || record.auditTrail() == null || record.auditTrail().isEmpty()) {
            return false;
        }
        String expectedPrev = sha256Hex("genesis:" + record.tenantId() + ":" + record.id());
        int expectedSeq = 1;
        for (AirGappedAuditTransition tr : record.auditTrail()) {
            if (tr.sequenceNum() != expectedSeq) {
                return false;
            }
            if (!constantTimeHexEquals(expectedPrev, tr.prevChecksum())) {
                return false;
            }
            String recomputed =
                    computeTransitionChecksum(
                            tr.prevChecksum(),
                            tr.policyId(),
                            tr.sequenceNum(),
                            tr.fromState(),
                            tr.toState(),
                            tr.actorId(),
                            tr.eventType(),
                            tr.reason());
            if (!constantTimeHexEquals(recomputed, tr.checksum())) {
                return false;
            }
            expectedPrev = tr.checksum();
            expectedSeq++;
        }
        return constantTimeHexEquals(expectedPrev, record.auditChecksum());
    }

    private List<PluginManifest> applyAbiLens(
            List<PluginManifest> rawPlugins, String requestedAbiVersion, boolean airGappedMode) {
        List<PluginManifest> normalized = new ArrayList<>(rawPlugins.size());
        Set<String> seenPluginIds = new LinkedHashSet<>();

        for (PluginManifest plugin : rawPlugins) {
            if (plugin == null) {
                throw new IllegalArgumentException("Plugin manifest entry must not be null");
            }
            String pluginId = requireNonBlank(plugin.pluginId(), "pluginId");
            if (!seenPluginIds.add(pluginId)) {
                throw new IllegalArgumentException("Duplicate pluginId in manifest: " + pluginId);
            }
            String pluginName = requireNonBlank(plugin.name(), "plugin.name");
            String pluginAbi =
                    plugin.abiVersion() == null || plugin.abiVersion().isBlank()
                            ? requestedAbiVersion
                            : normalizeAndValidateAbiVersion(plugin.abiVersion());

            if (airGappedMode) {
                validateAirGappedEndpoints(pluginId, plugin.configuredEndpoints());
            }

            List<CapabilityGrant> lensedCapabilities =
                    lensCapabilities(plugin.capabilities(), requestedAbiVersion);

            normalized.add(
                    new PluginManifest(
                            pluginId,
                            pluginName,
                            pluginAbi,
                            plugin.dependsOn(),
                            lensedCapabilities,
                            plugin.configuredEndpoints()));
        }
        return normalized;
    }

    private List<CapabilityGrant> lensCapabilities(
            List<CapabilityGrant> capabilities, String targetAbiVersion) {
        if (capabilities == null || capabilities.isEmpty()) {
            return List.of();
        }
        List<CapabilityGrant> out = new ArrayList<>(capabilities.size());
        for (CapabilityGrant grant : capabilities) {
            if (grant == null) {
                throw new IllegalArgumentException("Capability grant must not be null");
            }
            String capId = requireNonBlank(grant.capabilityId(), "capabilityId");
            String resourceType = requireNonBlank(grant.resourceType(), "resourceType");
            String relation = requireNonBlank(grant.relation(), "relation");
            Set<String> normalizedRoles = new LinkedHashSet<>();
            for (String role : grant.allowedRoles()) {
                if (role != null && !role.isBlank()) {
                    normalizedRoles.add(role.trim().toUpperCase(Locale.ROOT));
                }
            }
            if ("v2".equals(targetAbiVersion) && !resourceType.startsWith("rebac.v2.")) {
                resourceType = "rebac.v2." + resourceType;
            }
            out.add(
                    new CapabilityGrant(
                            capId,
                            resourceType,
                            relation.toLowerCase(Locale.ROOT),
                            normalizedRoles,
                            grant.offlineDeterministic()));
        }
        return out;
    }

    private void validateAirGappedEndpoints(String pluginId, List<String> endpoints) {
        if (endpoints == null || endpoints.isEmpty()) {
            return;
        }
        for (String rawEndpoint : endpoints) {
            if (rawEndpoint == null || rawEndpoint.isBlank()) {
                continue;
            }
            String trimmed = rawEndpoint.trim();
            URI uri;
            try {
                uri = URI.create(trimmed);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "Invalid endpoint URI for plugin " + pluginId + ": " + trimmed);
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!ALLOWED_LOCAL_SCHEMES.contains(scheme)) {
                throw new IllegalArgumentException(
                        "Outbound network egress URL forbidden in air-gapped mode for plugin "
                                + pluginId
                                + ": "
                                + trimmed);
            }
        }
    }

    private List<String> validateCapabilityDag(List<PluginManifest> plugins) {
        Map<String, PluginManifest> byId = new LinkedHashMap<>();
        for (PluginManifest plugin : plugins) {
            byId.put(plugin.pluginId(), plugin);
        }

        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        for (String id : byId.keySet()) {
            inDegree.put(id, 0);
            dependents.put(id, new ArrayList<>());
        }

        for (PluginManifest plugin : plugins) {
            Set<String> uniqueDeps = new LinkedHashSet<>(plugin.dependsOn());
            for (String dep : uniqueDeps) {
                if (dep == null || dep.isBlank() || !byId.containsKey(dep)) {
                    throw new IllegalArgumentException(
                            "Unknown plugin dependency '"
                                    + dep
                                    + "' referenced by plugin '"
                                    + plugin.pluginId()
                                    + "'");
                }
                if (dep.equals(plugin.pluginId())) {
                    throw new IllegalArgumentException(
                            "Self-referential cyclic dependency detected for plugin '"
                                    + plugin.pluginId()
                                    + "'");
                }
                dependents.get(dep).add(plugin.pluginId());
                inDegree.put(plugin.pluginId(), inDegree.get(plugin.pluginId()) + 1);
            }
        }

        Deque<String> queue = new ArrayDeque<>();
        inDegree.entrySet().stream()
                .filter(e -> e.getValue() == 0)
                .map(Map.Entry::getKey)
                .sorted()
                .forEach(queue::addLast);

        List<String> order = new ArrayList<>(plugins.size());
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            order.add(current);
            List<String> nextNodes = new ArrayList<>(dependents.get(current));
            nextNodes.sort(Comparator.naturalOrder());
            for (String dependent : nextNodes) {
                int updated = inDegree.get(dependent) - 1;
                inDegree.put(dependent, updated);
                if (updated == 0) {
                    queue.addLast(dependent);
                }
            }
        }

        if (order.size() != plugins.size()) {
            throw new IllegalArgumentException(
                    "Cyclic dependency detected in plugin capability DAG");
        }
        return order;
    }

    private void verifyOfflineRebacDeterminism(List<PluginManifest> plugins) {
        for (PluginManifest plugin : plugins) {
            validateAirGappedEndpoints(plugin.pluginId(), plugin.configuredEndpoints());
            for (CapabilityGrant grant : plugin.capabilities()) {
                if (!grant.offlineDeterministic()) {
                    throw new IllegalArgumentException(
                            "Capability is not declared offline-deterministic: "
                                    + grant.capabilityId());
                }
                if (grant.allowedRoles().isEmpty()) {
                    throw new IllegalArgumentException(
                            "Degraded offline ReBAC fallback requires explicit allowedRoles on capability "
                                    + grant.capabilityId());
                }
            }
        }
    }

    private String computePayloadSha256(
            String tenantId,
            String realmName,
            String abiVersion,
            boolean airGappedMode,
            List<PluginManifest> plugins,
            List<String> topologicalOrder) {
        Map<String, Object> canonical =
                canonicalPolicyPayload(
                        tenantId, realmName, abiVersion, airGappedMode, plugins, topologicalOrder);
        return sha256Hex(toCanonicalJson(canonical));
    }

    private String computePolicyDigest(
            String tenantId,
            String realmName,
            String abiVersion,
            boolean airGappedMode,
            List<PluginManifest> plugins,
            List<String> topologicalOrder) {
        Map<String, Object> canonical =
                canonicalPolicyPayload(
                        tenantId, realmName, abiVersion, airGappedMode, plugins, topologicalOrder);
        return hmacSha256Hex(toCanonicalJson(canonical));
    }

    private Map<String, Object> canonicalPolicyPayload(
            String tenantId,
            String realmName,
            String abiVersion,
            boolean airGappedMode,
            List<PluginManifest> plugins,
            List<String> topologicalOrder) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("tenantId", tenantId);
        map.put("realmName", realmName);
        map.put("abiVersion", abiVersion);
        map.put("airGappedMode", airGappedMode);
        map.put("topologicalOrder", topologicalOrder);
        map.put("plugins", plugins);
        return map;
    }

    private String toCanonicalJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize canonical policy payload", ex);
        }
    }

    private String computeTransitionChecksum(
            String prevChecksum,
            String policyId,
            int sequenceNum,
            String fromState,
            String toState,
            String actorId,
            String eventType,
            String reason) {
        String preimage =
                prevChecksum
                        + "|"
                        + policyId
                        + "|"
                        + sequenceNum
                        + "|"
                        + fromState
                        + "|"
                        + toState
                        + "|"
                        + actorId
                        + "|"
                        + eventType
                        + "|"
                        + (reason == null ? "" : reason);
        return sha256Hex(preimage);
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALGORITHM));
            byte[] raw = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] raw = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static boolean constantTimeHexEquals(String expectedHex, String providedHex) {
        if (expectedHex == null || providedHex == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                providedHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private static String normalizeAndValidateAbiVersion(String rawAbiVersion) {
        String normalized =
                rawAbiVersion == null || rawAbiVersion.isBlank()
                        ? "v1"
                        : rawAbiVersion.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_ABI_VERSIONS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "Unsupported ABI version '"
                            + rawAbiVersion
                            + "'; supported versions: "
                            + SUPPORTED_ABI_VERSIONS);
        }
        return normalized;
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private TenantCounters countersFor(String tenantId) {
        return usageByTenant.computeIfAbsent(tenantId, k -> new TenantCounters());
    }

    private void requirePolicyKey() {
        if (hmacKey == null) {
            throw new PolicyKeyUnavailableException();
        }
    }

    private static byte[] resolveSecretBytes(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        return null;
    }

    public Optional<AirGappedPolicyRecord> findPolicyOptional(String tenantId, String policyId) {
        return repository.findById(tenantId, policyId);
    }
}
