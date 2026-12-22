package stirling.software.SPDF.r32plugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r32plugin.R32PluginModels.CloudEventEnvelope;
import stirling.software.SPDF.r32plugin.R32PluginModels.CreateManifestResult;
import stirling.software.SPDF.r32plugin.R32PluginModels.CreatePluginManifestRequest;
import stirling.software.SPDF.r32plugin.R32PluginModels.DeleteManifestResult;
import stirling.software.SPDF.r32plugin.R32PluginModels.PluginManifestRecord;
import stirling.software.SPDF.r32plugin.R32PluginModels.PluginUsageRecord;
import stirling.software.SPDF.r32plugin.R32PluginModels.R32PluginException;
import stirling.software.SPDF.r32plugin.R32PluginModels.UpdateManifestResult;
import stirling.software.SPDF.r32plugin.R32PluginModels.UpdatePluginManifestRequest;
import stirling.software.SPDF.r32plugin.R32PluginModels.UsageSummary;

/**
 * Core service for R43-F32 (Sandboxed Plugin & Marketplace Hook Runtime). Enforces permission
 * allowlists, sandbox memory/timeout guardrails, SHA-256 manifest signature verification,
 * per-tenant rate limiting, optimistic locking, CloudEvents 1.0 emission, SSE fan-out, and
 * immutable usage ledger recording.
 */
@Service
public class R32PluginService {

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,126}$");
    private static final Pattern VERSION_PATTERN = Pattern.compile("^[0-9A-Za-z._+-]{1,64}$");
    private static final Pattern HOOK_EVENT_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9._:-]{1,126}$");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "SUSPENDED", "DEPRECATED");

    private static final int DEFAULT_RATE_LIMIT_PER_WINDOW = 60;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofSeconds(60);
    private static final long DEFAULT_SSE_TIMEOUT_MS = 30_000L;

    private final R32PluginRepository repository;
    private final Clock clock;
    private final int maxRequestsPerWindow;
    private final ConcurrentHashMap<String, Deque<Instant>> rateLimitWindows =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<SseSubscription> sseSubscribers =
            new CopyOnWriteArrayList<>();

    private record SseSubscription(String tenantId, SseEmitter emitter) {}

    @Autowired
    public R32PluginService(R32PluginRepository repository) {
        this(repository, Clock.systemUTC(), DEFAULT_RATE_LIMIT_PER_WINDOW);
    }

    public R32PluginService(R32PluginRepository repository, Clock clock, int maxRequestsPerWindow) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.maxRequestsPerWindow = Math.max(1, maxRequestsPerWindow);
    }

    public CreateManifestResult createManifest(
            PlatformAuthPrincipal principal,
            String headerIdempotencyKey,
            CreatePluginManifestRequest request) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new R32PluginException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String pluginSlug = validateSlug(request.pluginSlug());
        String pluginVersion = validateVersion(request.pluginVersion());
        String hookEvent = validateHookEvent(request.hookEvent());
        List<String> permissions = validateAndNormalizePermissions(request.permissions());
        int sandboxMemoryMb =
                validateSandboxMemoryMb(
                        request.sandboxMemoryMb() == null
                                ? R32PluginModels.DEFAULT_SANDBOX_MEMORY_MB
                                : request.sandboxMemoryMb());
        int sandboxTimeoutMs =
                validateSandboxTimeoutMs(
                        request.sandboxTimeoutMs() == null
                                ? R32PluginModels.DEFAULT_SANDBOX_TIMEOUT_MS
                                : request.sandboxTimeoutMs());
        boolean enabled = request.enabled() == null || request.enabled();

        String expectedSignature =
                computeManifestSignatureSha256(
                        pluginSlug,
                        pluginVersion,
                        hookEvent,
                        permissions,
                        sandboxMemoryMb,
                        sandboxTimeoutMs);
        verifySignatureSha256(request.signatureSha256(), expectedSignature);

        String payloadSha256 =
                computePayloadSha256(
                        pluginSlug,
                        pluginVersion,
                        hookEvent,
                        permissions,
                        expectedSignature,
                        sandboxMemoryMb,
                        sandboxTimeoutMs,
                        enabled);

        Optional<PluginManifestRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(principal.tenantId(), idempotencyKey);
        if (existingOpt.isPresent()) {
            PluginManifestRecord existing = existingOpt.get();
            if (!MessageDigest.isEqual(
                    existing.payloadSha256().getBytes(StandardCharsets.UTF_8),
                    payloadSha256.getBytes(StandardCharsets.UTF_8))) {
                throw new R32PluginException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key was already used with a different manifest payload",
                        false);
            }
            CloudEventEnvelope replayEvent =
                    buildCloudEvent("manifest.replayed", existing, principal);
            recordUsage(
                    principal,
                    existing.id(),
                    "CREATE_REPLAY",
                    200,
                    R32PluginModels.CLOUD_EVENT_TYPE);
            return new CreateManifestResult(existing, true, replayEvent);
        }

        Instant now = clock.instant();
        String id = "plg_" + UUID.randomUUID().toString().replace("-", "");
        PluginManifestRecord record =
                new PluginManifestRecord(
                        id,
                        principal.tenantId(),
                        idempotencyKey,
                        pluginSlug,
                        pluginVersion,
                        hookEvent,
                        permissions,
                        expectedSignature,
                        sandboxMemoryMb,
                        sandboxTimeoutMs,
                        enabled,
                        enabled ? "ACTIVE" : "SUSPENDED",
                        payloadSha256,
                        1,
                        principal.principalId(),
                        now,
                        now);

        PluginManifestRecord persisted = repository.insert(record);
        CloudEventEnvelope event = buildCloudEvent("manifest.created", persisted, principal);
        recordUsage(principal, persisted.id(), "CREATE", 201, R32PluginModels.CLOUD_EVENT_TYPE);
        broadcastToTenant(principal.tenantId(), event);
        return new CreateManifestResult(persisted, false, event);
    }

    public List<PluginManifestRecord> listManifests(
            PlatformAuthPrincipal principal, String hookEvent, Boolean enabled, int limit) {
        enforceRateLimit(principal.tenantId());
        List<PluginManifestRecord> manifests =
                repository.listByTenant(principal.tenantId(), hookEvent, enabled, limit);
        recordUsage(principal, null, "LIST", 200, R32PluginModels.CLOUD_EVENT_TYPE);
        return manifests;
    }

    public PluginManifestRecord getManifest(PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        PluginManifestRecord found =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new R32PluginException(
                                                404,
                                                "MANIFEST_NOT_FOUND",
                                                "Plugin manifest not found for tenant",
                                                false));
        recordUsage(principal, found.id(), "GET", 200, R32PluginModels.CLOUD_EVENT_TYPE);
        return found;
    }

    public UpdateManifestResult updateManifest(
            PlatformAuthPrincipal principal,
            String id,
            Integer expectedVersionHeader,
            UpdatePluginManifestRequest request) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new R32PluginException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        PluginManifestRecord existing =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new R32PluginException(
                                                404,
                                                "MANIFEST_NOT_FOUND",
                                                "Plugin manifest not found for tenant",
                                                false));

        Integer expectedVersion =
                request.version() != null ? request.version() : expectedVersionHeader;
        if (expectedVersion == null) {
            throw new R32PluginException(
                    400,
                    "VERSION_REQUIRED",
                    "Optimistic locking requires 'version' in body or 'If-Match' header",
                    false);
        }
        if (expectedVersion != existing.version()) {
            throw new R32PluginException(
                    409,
                    "VERSION_CONFLICT",
                    "Manifest version conflict: expected "
                            + expectedVersion
                            + " but current version is "
                            + existing.version(),
                    false);
        }

        String nextVersionStr =
                request.pluginVersion() != null
                        ? validateVersion(request.pluginVersion())
                        : existing.pluginVersion();
        String nextHookEvent =
                request.hookEvent() != null
                        ? validateHookEvent(request.hookEvent())
                        : existing.hookEvent();
        List<String> nextPermissions =
                request.permissions() != null
                        ? validateAndNormalizePermissions(request.permissions())
                        : existing.permissions();
        int nextMemoryMb =
                request.sandboxMemoryMb() != null
                        ? validateSandboxMemoryMb(request.sandboxMemoryMb())
                        : existing.sandboxMemoryMb();
        int nextTimeoutMs =
                request.sandboxTimeoutMs() != null
                        ? validateSandboxTimeoutMs(request.sandboxTimeoutMs())
                        : existing.sandboxTimeoutMs();
        boolean nextEnabled = request.enabled() != null ? request.enabled() : existing.enabled();
        String nextStatus =
                request.status() != null
                        ? validateStatus(request.status())
                        : (nextEnabled ? "ACTIVE" : "SUSPENDED");

        String expectedSignature =
                computeManifestSignatureSha256(
                        existing.pluginSlug(),
                        nextVersionStr,
                        nextHookEvent,
                        nextPermissions,
                        nextMemoryMb,
                        nextTimeoutMs);

        String candidateSignature =
                request.signatureSha256() != null
                        ? request.signatureSha256()
                        : existing.signatureSha256();
        verifySignatureSha256(candidateSignature, expectedSignature);

        String nextPayloadSha256 =
                computePayloadSha256(
                        existing.pluginSlug(),
                        nextVersionStr,
                        nextHookEvent,
                        nextPermissions,
                        expectedSignature,
                        nextMemoryMb,
                        nextTimeoutMs,
                        nextEnabled);

        Instant now = clock.instant();
        PluginManifestRecord updated =
                new PluginManifestRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.pluginSlug(),
                        nextVersionStr,
                        nextHookEvent,
                        nextPermissions,
                        expectedSignature,
                        nextMemoryMb,
                        nextTimeoutMs,
                        nextEnabled,
                        nextStatus,
                        nextPayloadSha256,
                        existing.version() + 1,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);

        PluginManifestRecord persisted =
                repository
                        .updateWithOptimisticLock(updated, expectedVersion)
                        .orElseThrow(
                                () ->
                                        new R32PluginException(
                                                409,
                                                "VERSION_CONFLICT",
                                                "Concurrent update detected while updating plugin manifest",
                                                true));

        CloudEventEnvelope event = buildCloudEvent("manifest.updated", persisted, principal);
        recordUsage(principal, persisted.id(), "UPDATE", 200, R32PluginModels.CLOUD_EVENT_TYPE);
        broadcastToTenant(principal.tenantId(), event);
        return new UpdateManifestResult(persisted, event);
    }

    public DeleteManifestResult deleteManifest(PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        PluginManifestRecord existing =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new R32PluginException(
                                                404,
                                                "MANIFEST_NOT_FOUND",
                                                "Plugin manifest not found for tenant",
                                                false));

        boolean deleted = repository.deleteById(principal.tenantId(), id);
        if (!deleted) {
            throw new R32PluginException(
                    404, "MANIFEST_NOT_FOUND", "Plugin manifest not found for tenant", false);
        }

        CloudEventEnvelope event = buildCloudEvent("manifest.deleted", existing, principal);
        recordUsage(principal, existing.id(), "DELETE", 200, R32PluginModels.CLOUD_EVENT_TYPE);
        broadcastToTenant(principal.tenantId(), event);
        return new DeleteManifestResult(existing.id(), true, event);
    }

    public UsageSummary getUsageSummary(PlatformAuthPrincipal principal, int recentLimit) {
        enforceRateLimit(principal.tenantId());
        recordUsage(principal, null, "USAGE", 200, R32PluginModels.CLOUD_EVENT_TYPE);
        return repository.summarizeUsage(principal.tenantId(), recentLimit);
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        SseEmitter emitter = new SseEmitter(DEFAULT_SSE_TIMEOUT_MS);
        SseSubscription subscription = new SseSubscription(principal.tenantId(), emitter);
        sseSubscribers.add(subscription);

        Runnable cleanup = () -> sseSubscribers.remove(subscription);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(err -> cleanup.run());

        Map<String, Object> handshake = new LinkedHashMap<>();
        handshake.put("tenantId", principal.tenantId());
        handshake.put("eventType", R32PluginModels.CLOUD_EVENT_TYPE);
        handshake.put("connectedAt", clock.instant().toString());
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(UUID.randomUUID().toString())
                            .name("connected")
                            .data(handshake));
        } catch (IOException ex) {
            sseSubscribers.remove(subscription);
        }

        recordUsage(principal, null, "STREAM_SUBSCRIBE", 200, R32PluginModels.CLOUD_EVENT_TYPE);
        return emitter;
    }

    public int activeSubscriberCount(String tenantId) {
        int count = 0;
        for (SseSubscription sub : sseSubscribers) {
            if (sub.tenantId().equals(tenantId)) {
                count++;
            }
        }
        return count;
    }

    /** Computes the deterministic canonical SHA-256 signature for a plugin manifest. */
    public static String computeManifestSignatureSha256(
            String pluginSlug,
            String pluginVersion,
            String hookEvent,
            List<String> permissions,
            int sandboxMemoryMb,
            int sandboxTimeoutMs) {
        List<String> sortedPerms = new ArrayList<>();
        if (permissions != null) {
            for (String p : permissions) {
                if (p != null && !p.isBlank()) {
                    sortedPerms.add(p.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        sortedPerms.sort(String::compareTo);
        String canonical =
                String.join(
                        "|",
                        safeTrim(pluginSlug),
                        safeTrim(pluginVersion),
                        safeTrim(hookEvent),
                        String.join(",", sortedPerms),
                        Integer.toString(sandboxMemoryMb),
                        Integer.toString(sandboxTimeoutMs));
        return sha256Hex(canonical);
    }

    private static String computePayloadSha256(
            String pluginSlug,
            String pluginVersion,
            String hookEvent,
            List<String> permissions,
            String signatureSha256,
            int sandboxMemoryMb,
            int sandboxTimeoutMs,
            boolean enabled) {
        String canonical =
                String.join(
                        "|",
                        pluginSlug,
                        pluginVersion,
                        hookEvent,
                        String.join(",", permissions),
                        signatureSha256,
                        Integer.toString(sandboxMemoryMb),
                        Integer.toString(sandboxTimeoutMs),
                        Boolean.toString(enabled));
        return sha256Hex(canonical);
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(RATE_LIMIT_WINDOW);
        Deque<Instant> window = rateLimitWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && !window.peekFirst().isAfter(cutoff)) {
                window.pollFirst();
            }
            if (window.size() >= maxRequestsPerWindow) {
                throw new R32PluginException(
                        429,
                        "RATE_LIMIT_EXCEEDED",
                        "Per-tenant plugin runtime rate limit exceeded ("
                                + maxRequestsPerWindow
                                + " requests per 60s)",
                        true);
            }
            window.addLast(now);
        }
    }

    private void broadcastToTenant(String tenantId, CloudEventEnvelope event) {
        for (SseSubscription sub : sseSubscribers) {
            if (!sub.tenantId().equals(tenantId)) {
                continue;
            }
            try {
                sub.emitter()
                        .send(SseEmitter.event().id(event.id()).name(event.type()).data(event));
            } catch (IOException | IllegalStateException ex) {
                sseSubscribers.remove(sub);
            }
        }
    }

    private CloudEventEnvelope buildCloudEvent(
            String action, PluginManifestRecord manifest, PlatformAuthPrincipal principal) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("tenantId", manifest.tenantId());
        data.put("manifestId", manifest.id());
        data.put("pluginSlug", manifest.pluginSlug());
        data.put("pluginVersion", manifest.pluginVersion());
        data.put("hookEvent", manifest.hookEvent());
        data.put("permissions", manifest.permissions());
        data.put("sandboxMemoryMb", manifest.sandboxMemoryMb());
        data.put("sandboxTimeoutMs", manifest.sandboxTimeoutMs());
        data.put("enabled", manifest.enabled());
        data.put("status", manifest.status());
        data.put("version", manifest.version());
        data.put("actorId", principal.principalId());
        return new CloudEventEnvelope(
                R32PluginModels.CLOUD_EVENT_SPEC_VERSION,
                "evt_" + UUID.randomUUID().toString().replace("-", ""),
                R32PluginModels.CLOUD_EVENT_SOURCE,
                R32PluginModels.CLOUD_EVENT_TYPE,
                manifest.id(),
                clock.instant().toString(),
                "application/json",
                data);
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String manifestId,
            String operation,
            int statusCode,
            String eventType) {
        PluginUsageRecord usage =
                new PluginUsageRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        manifestId,
                        operation,
                        principal.principalId(),
                        1,
                        statusCode,
                        eventType,
                        principal.correlationId() == null || principal.correlationId().isBlank()
                                ? UUID.randomUUID().toString()
                                : principal.correlationId(),
                        clock.instant());
        repository.appendUsage(usage);
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate =
                (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : safeTrim(bodyKey);
        if (candidate.isEmpty()) {
            return "idem_" + UUID.randomUUID().toString().replace("-", "");
        }
        if (candidate.length() > 128) {
            throw new R32PluginException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key exceeds 128 characters",
                    false);
        }
        return candidate;
    }

    private static String validateSlug(String pluginSlug) {
        String trimmed = safeTrim(pluginSlug).toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || !SLUG_PATTERN.matcher(trimmed).matches()) {
            throw new R32PluginException(
                    400,
                    "INVALID_PLUGIN_SLUG",
                    "pluginSlug must match ^[a-z0-9][a-z0-9._-]{1,126}$",
                    false);
        }
        return trimmed;
    }

    private static String validateVersion(String pluginVersion) {
        String trimmed = safeTrim(pluginVersion);
        if (trimmed.isEmpty() || !VERSION_PATTERN.matcher(trimmed).matches()) {
            throw new R32PluginException(
                    400,
                    "INVALID_PLUGIN_VERSION",
                    "pluginVersion must be a valid non-empty version identifier",
                    false);
        }
        return trimmed;
    }

    private static String validateHookEvent(String hookEvent) {
        String trimmed = safeTrim(hookEvent).toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || !HOOK_EVENT_PATTERN.matcher(trimmed).matches()) {
            throw new R32PluginException(
                    400,
                    "INVALID_HOOK_EVENT",
                    "hookEvent must match ^[a-z0-9][a-z0-9._:-]{1,126}$",
                    false);
        }
        return trimmed;
    }

    private static List<String> validateAndNormalizePermissions(List<String> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            throw new R32PluginException(
                    400,
                    "INVALID_PERMISSIONS",
                    "At least one allowlisted permission is required",
                    false);
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String raw : permissions) {
            String perm = safeTrim(raw).toLowerCase(Locale.ROOT);
            if (!R32PluginModels.ALLOWED_PERMISSIONS.contains(perm)) {
                throw new R32PluginException(
                        400,
                        "INVALID_PERMISSIONS",
                        "Disallowed plugin permission: '"
                                + raw
                                + "'. Allowed permissions: "
                                + R32PluginModels.ALLOWED_PERMISSIONS,
                        false);
            }
            normalized.add(perm);
        }
        List<String> sorted = new ArrayList<>(normalized);
        sorted.sort(String::compareTo);
        return List.copyOf(sorted);
    }

    private static int validateSandboxMemoryMb(int memoryMb) {
        if (memoryMb < R32PluginModels.MIN_SANDBOX_MEMORY_MB
                || memoryMb > R32PluginModels.MAX_SANDBOX_MEMORY_MB) {
            throw new R32PluginException(
                    400,
                    "SANDBOX_LIMIT_EXCEEDED",
                    "sandboxMemoryMb must be between "
                            + R32PluginModels.MIN_SANDBOX_MEMORY_MB
                            + " and "
                            + R32PluginModels.MAX_SANDBOX_MEMORY_MB,
                    false);
        }
        return memoryMb;
    }

    private static int validateSandboxTimeoutMs(int timeoutMs) {
        if (timeoutMs < R32PluginModels.MIN_SANDBOX_TIMEOUT_MS
                || timeoutMs > R32PluginModels.MAX_SANDBOX_TIMEOUT_MS) {
            throw new R32PluginException(
                    400,
                    "SANDBOX_LIMIT_EXCEEDED",
                    "sandboxTimeoutMs must be between "
                            + R32PluginModels.MIN_SANDBOX_TIMEOUT_MS
                            + " and "
                            + R32PluginModels.MAX_SANDBOX_TIMEOUT_MS,
                    false);
        }
        return timeoutMs;
    }

    private static String validateStatus(String status) {
        String normalized = safeTrim(status).toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(normalized)) {
            throw new R32PluginException(
                    400, "INVALID_STATUS", "status must be one of " + VALID_STATUSES, false);
        }
        return normalized;
    }

    private static void verifySignatureSha256(String provided, String expected) {
        String normalized = safeTrim(provided).toLowerCase(Locale.ROOT);
        if (!SHA256_HEX_PATTERN.matcher(normalized).matches()) {
            throw new R32PluginException(
                    400,
                    "INVALID_MANIFEST_SIGNATURE",
                    "signatureSha256 must be a valid 64-character lowercase SHA-256 hex digest",
                    false);
        }
        if (!MessageDigest.isEqual(
                normalized.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            throw new R32PluginException(
                    400,
                    "INVALID_MANIFEST_SIGNATURE",
                    "SHA-256 manifest signature verification failed",
                    false);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }
}
