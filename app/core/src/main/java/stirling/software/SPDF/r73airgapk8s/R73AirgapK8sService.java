package stirling.software.SPDF.r73airgapk8s;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.ApiErrorException;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.CreateHelmReleaseRequest;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.CreateHelmReleaseResult;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.HelmReleaseRecord;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.UpdateHelmReleaseRequest;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.UsageEventRecord;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for R43-F73 (Sovereign Air-Gapped K8s Helm Suite).
 *
 * <p>Enforces tenant isolation, idempotency replay detection via canonical SHA-256 payload hashing,
 * HMAC-SHA256 manifest signing, optimistic concurrency control, and real-time SSE event streaming.
 */
@Service
public class R73AirgapK8sService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final long SSE_TIMEOUT_MS = 180_000L;

    private static final Pattern DNS_LABEL_PATTERN =
            Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");
    private static final Pattern MIRROR_URI_PATTERN =
            Pattern.compile("^(https?|oci)://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+$");

    private final R73AirgapK8sRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKeyBytes;
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> tenantEmitters =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    public R73AirgapK8sService(
            R73AirgapK8sRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r73.airgap.hmac-secret:r73-sovereign-airgap-helm-default-key}")
                    String hmacSecret) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        String effectiveSecret =
                (hmacSecret == null || hmacSecret.isBlank())
                        ? "r73-sovereign-airgap-helm-default-key"
                        : hmacSecret;
        this.hmacKeyBytes = effectiveSecret.getBytes(StandardCharsets.UTF_8);
    }

    public CreateHelmReleaseResult createRelease(
            PlatformAuthPrincipal principal,
            String rawIdempotencyKey,
            CreateHelmReleaseRequest request) {
        requirePrincipal(principal);
        if (request == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                (rawIdempotencyKey == null || rawIdempotencyKey.isBlank())
                        ? UUID.randomUUID().toString()
                        : rawIdempotencyKey.trim();
        if (idempotencyKey.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must not exceed 128 chars");
        }

        String releaseName = validateDnsLabel(request.releaseName(), "releaseName");
        String k8sNamespace = validateDnsLabel(request.k8sNamespace(), "k8sNamespace");
        String registryMirrorUri = validateMirrorUri(request.registryMirrorUri());
        int replicaCount = validateReplicaCount(request.replicaCount());
        boolean fipsStrictMode = request.fipsStrictMode() == null || request.fipsStrictMode();
        boolean egressDenyAll = request.egressDenyAll() == null || request.egressDenyAll();
        String status = validateStatus(request.status(), R73AirgapK8sModels.STATUS_DRAFT);

        String payloadSha256 =
                computePayloadSha256(
                        principal.tenantId(),
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        replicaCount,
                        fipsStrictMode,
                        egressDenyAll,
                        status);

        Optional<HelmReleaseRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(principal.tenantId(), idempotencyKey);
        if (existingOpt.isPresent()) {
            HelmReleaseRecord existing = existingOpt.get();
            if (existing.payloadSha256().equals(payloadSha256)) {
                return new CreateHelmReleaseResult(existing, true);
            }
            throw new ApiErrorException(
                    409,
                    "IDEMPOTENCY_PAYLOAD_MISMATCH",
                    "Idempotency-Key was already used with a different Helm release payload");
        }

        Instant now = Instant.now();
        String id = "r73-" + UUID.randomUUID();
        String manifestHmac =
                computeManifestHmac(
                        id,
                        principal.tenantId(),
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        replicaCount,
                        fipsStrictMode,
                        egressDenyAll,
                        status,
                        1L);

        HelmReleaseRecord record =
                new HelmReleaseRecord(
                        id,
                        principal.tenantId(),
                        idempotencyKey,
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        replicaCount,
                        fipsStrictMode,
                        egressDenyAll,
                        manifestHmac,
                        status,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        HelmReleaseRecord saved = repository.insert(record);
        UsageEventRecord usage =
                recordUsage(principal, saved, "CREATE", 201, "helm_release.created");
        broadcastEvent(principal.tenantId(), "helm_release.created", saved, usage);
        return new CreateHelmReleaseResult(saved, false);
    }

    public HelmReleaseRecord getRelease(PlatformAuthPrincipal principal, String id) {
        requirePrincipal(principal);
        String releaseId = validateReleaseId(id);
        return repository
                .findByTenantAndId(principal.tenantId(), releaseId)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404,
                                        "HELM_RELEASE_NOT_FOUND",
                                        "Helm release not found for tenant: " + releaseId));
    }

    public List<HelmReleaseRecord> listReleases(
            PlatformAuthPrincipal principal, String status, Integer limit, Integer offset) {
        requirePrincipal(principal);
        String normalizedStatus = null;
        if (status != null && !status.isBlank()) {
            normalizedStatus = validateStatus(status, null);
        }
        int safeLimit = normalizeLimit(limit);
        int safeOffset = (offset == null || offset < 0) ? 0 : offset;
        return repository.listByTenant(
                principal.tenantId(), normalizedStatus, safeLimit, safeOffset);
    }

    public HelmReleaseRecord updateRelease(
            PlatformAuthPrincipal principal, String id, UpdateHelmReleaseRequest request) {
        requirePrincipal(principal);
        if (request == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }
        String releaseId = validateReleaseId(id);
        HelmReleaseRecord current = getRelease(principal, releaseId);

        if (request.expectedVersion() != null && request.expectedVersion() != current.version()) {
            throw new ApiErrorException(
                    409,
                    "VERSION_CONFLICT",
                    "Expected version "
                            + request.expectedVersion()
                            + " does not match current version "
                            + current.version());
        }

        String releaseName =
                request.releaseName() == null
                        ? current.releaseName()
                        : validateDnsLabel(request.releaseName(), "releaseName");
        String k8sNamespace =
                request.k8sNamespace() == null
                        ? current.k8sNamespace()
                        : validateDnsLabel(request.k8sNamespace(), "k8sNamespace");
        String registryMirrorUri =
                request.registryMirrorUri() == null
                        ? current.registryMirrorUri()
                        : validateMirrorUri(request.registryMirrorUri());
        int replicaCount =
                request.replicaCount() == null
                        ? current.replicaCount()
                        : validateReplicaCount(request.replicaCount());
        boolean fipsStrictMode =
                request.fipsStrictMode() == null
                        ? current.fipsStrictMode()
                        : request.fipsStrictMode();
        boolean egressDenyAll =
                request.egressDenyAll() == null ? current.egressDenyAll() : request.egressDenyAll();
        String status =
                request.status() == null
                        ? current.status()
                        : validateStatus(request.status(), current.status());

        long nextVersion = current.version() + 1L;
        String payloadSha256 =
                computePayloadSha256(
                        principal.tenantId(),
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        replicaCount,
                        fipsStrictMode,
                        egressDenyAll,
                        status);
        String manifestHmac =
                computeManifestHmac(
                        current.id(),
                        principal.tenantId(),
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        replicaCount,
                        fipsStrictMode,
                        egressDenyAll,
                        status,
                        nextVersion);

        HelmReleaseRecord updated =
                new HelmReleaseRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        replicaCount,
                        fipsStrictMode,
                        egressDenyAll,
                        manifestHmac,
                        status,
                        payloadSha256,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        Instant.now());

        boolean applied = repository.updateWithVersionCheck(updated, current.version());
        if (!applied) {
            throw new ApiErrorException(
                    409,
                    "VERSION_CONFLICT",
                    "Concurrent update detected for Helm release " + releaseId);
        }

        UsageEventRecord usage =
                recordUsage(principal, updated, "UPDATE", 200, "helm_release.updated");
        broadcastEvent(principal.tenantId(), "helm_release.updated", updated, usage);
        return updated;
    }

    public void deleteRelease(PlatformAuthPrincipal principal, String id) {
        requirePrincipal(principal);
        String releaseId = validateReleaseId(id);
        HelmReleaseRecord existing = getRelease(principal, releaseId);
        boolean deleted = repository.deleteByTenantAndId(principal.tenantId(), releaseId);
        if (!deleted) {
            throw new ApiErrorException(
                    404,
                    "HELM_RELEASE_NOT_FOUND",
                    "Helm release not found for tenant: " + releaseId);
        }
        broadcastDeleteEvent(principal.tenantId(), existing);
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        requirePrincipal(principal);
        int safeLimit = normalizeLimit(limit);
        long totalOps = repository.countUsageByTenant(principal.tenantId());
        long totalReplicas = repository.sumReplicasUsageByTenant(principal.tenantId());
        List<UsageEventRecord> events =
                repository.listUsageByTenant(principal.tenantId(), safeLimit);
        return new UsageSummaryResponse(principal.tenantId(), totalOps, totalReplicas, events);
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        requirePrincipal(principal);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        String tenantId = principal.tenantId();
        CopyOnWriteArrayList<SseEmitter> list =
                tenantEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(err -> list.remove(emitter));
        try {
            emitter.send(
                    SseEmitter.event()
                            .name("connected")
                            .data(
                                    Map.of(
                                            "tenantId",
                                            tenantId,
                                            "timestamp",
                                            Instant.now().toString())));
        } catch (Exception ignored) {
            list.remove(emitter);
        }
        return emitter;
    }

    public String computeManifestHmac(
            String id,
            String tenantId,
            String releaseName,
            String k8sNamespace,
            String registryMirrorUri,
            int replicaCount,
            boolean fipsStrictMode,
            boolean egressDenyAll,
            String status,
            long version) {
        String canonical =
                String.join(
                        "|",
                        id,
                        tenantId,
                        releaseName,
                        k8sNamespace,
                        registryMirrorUri,
                        Integer.toString(replicaCount),
                        Boolean.toString(fipsStrictMode),
                        Boolean.toString(egressDenyAll),
                        status,
                        Long.toString(version));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            byte[] digest = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new ApiErrorException(
                    500, "CRYPTO_ERROR", "Failed to compute HMAC-SHA256 manifest signature");
        }
    }

    public String computePayloadSha256(
            String tenantId,
            String releaseName,
            String k8sNamespace,
            String registryMirrorUri,
            int replicaCount,
            boolean fipsStrictMode,
            boolean egressDenyAll,
            String status) {
        Map<String, Object> canonicalMap = new LinkedHashMap<>();
        canonicalMap.put("tenantId", tenantId);
        canonicalMap.put("releaseName", releaseName);
        canonicalMap.put("k8sNamespace", k8sNamespace);
        canonicalMap.put("registryMirrorUri", registryMirrorUri);
        canonicalMap.put("replicaCount", replicaCount);
        canonicalMap.put("fipsStrictMode", fipsStrictMode);
        canonicalMap.put("egressDenyAll", egressDenyAll);
        canonicalMap.put("status", status);
        try {
            String json = objectMapper.writeValueAsString(canonicalMap);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new ApiErrorException(
                    500, "HASH_ERROR", "Failed to compute SHA-256 payload digest");
        }
    }

    private UsageEventRecord recordUsage(
            PlatformAuthPrincipal principal,
            HelmReleaseRecord record,
            String operation,
            int httpStatus,
            String eventType) {
        String correlationId =
                (principal.correlationId() == null || principal.correlationId().isBlank())
                        ? UUID.randomUUID().toString()
                        : principal.correlationId();
        UsageEventRecord event =
                new UsageEventRecord(
                        "u73-" + UUID.randomUUID(),
                        principal.tenantId(),
                        record.id(),
                        operation,
                        principal.principalId(),
                        record.idempotencyKey(),
                        record.replicaCount(),
                        httpStatus,
                        eventType,
                        correlationId,
                        Instant.now());
        repository.insertUsageEvent(event);
        return event;
    }

    private void broadcastEvent(
            String tenantId, String eventName, HelmReleaseRecord record, UsageEventRecord usage) {
        List<SseEmitter> emitters = tenantEmitters.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", eventName);
        payload.put("releaseId", record.id());
        payload.put("status", record.status());
        payload.put("version", record.version());
        payload.put("replicaCount", record.replicaCount());
        payload.put("correlationId", usage.correlationId());
        payload.put("timestamp", Instant.now().toString());
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(payload));
            } catch (Exception ignored) {
                emitters.remove(emitter);
            }
        }
    }

    private void broadcastDeleteEvent(String tenantId, HelmReleaseRecord record) {
        List<SseEmitter> emitters = tenantEmitters.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "helm_release.deleted");
        payload.put("releaseId", record.id());
        payload.put("timestamp", Instant.now().toString());
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name("helm_release.deleted").data(payload));
            } catch (Exception ignored) {
                emitters.remove(emitter);
            }
        }
    }

    private static void requirePrincipal(PlatformAuthPrincipal principal) {
        if (principal == null || principal.tenantId() == null || principal.tenantId().isBlank()) {
            throw new ApiErrorException(401, "UNAUTHENTICATED", "Verified principal is required");
        }
    }

    private static String validateReleaseId(String id) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new ApiErrorException(400, "INVALID_ID", "Release ID is invalid");
        }
        return id.trim();
    }

    private static String validateDnsLabel(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(Locale.ROOT),
                    fieldName + " is required");
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        if (!DNS_LABEL_PATTERN.matcher(trimmed).matches()) {
            throw new ApiErrorException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(Locale.ROOT),
                    fieldName + " must be a valid Kubernetes DNS label");
        }
        return trimmed;
    }

    private static String validateMirrorUri(String uri) {
        if (uri == null || uri.isBlank()) {
            throw new ApiErrorException(
                    400, "INVALID_REGISTRY_MIRROR_URI", "registryMirrorUri is required");
        }
        String trimmed = uri.trim();
        if (trimmed.length() > 512 || !MIRROR_URI_PATTERN.matcher(trimmed).matches()) {
            throw new ApiErrorException(
                    400,
                    "INVALID_REGISTRY_MIRROR_URI",
                    "registryMirrorUri must be a valid https://, http://, or oci:// URI");
        }
        return trimmed;
    }

    private static int validateReplicaCount(Integer replicaCount) {
        if (replicaCount == null
                || replicaCount < R73AirgapK8sModels.MIN_REPLICAS
                || replicaCount > R73AirgapK8sModels.MAX_REPLICAS) {
            throw new ApiErrorException(
                    400,
                    "INVALID_REPLICA_COUNT",
                    "replicaCount must be between "
                            + R73AirgapK8sModels.MIN_REPLICAS
                            + " and "
                            + R73AirgapK8sModels.MAX_REPLICAS);
        }
        return replicaCount;
    }

    private static String validateStatus(String rawStatus, String defaultValue) {
        if (rawStatus == null || rawStatus.isBlank()) {
            if (defaultValue != null) {
                return defaultValue;
            }
            throw new ApiErrorException(400, "INVALID_STATUS", "status is required");
        }
        String normalized = rawStatus.trim().toUpperCase(Locale.ROOT);
        if (!R73AirgapK8sModels.VALID_STATUSES.contains(normalized)) {
            throw new ApiErrorException(
                    400,
                    "INVALID_STATUS",
                    "status must be one of DRAFT, RENDERED, VERIFIED, DEPLOYED");
        }
        return normalized;
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }
}
