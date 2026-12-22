package stirling.software.SPDF.r27sso;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r27sso.R27SsoModels.AuditChainVerification;
import stirling.software.SPDF.r27sso.R27SsoModels.CloudEventEnvelope;
import stirling.software.SPDF.r27sso.R27SsoModels.CreateSsoConnectionRequest;
import stirling.software.SPDF.r27sso.R27SsoModels.CreateSsoOutcome;
import stirling.software.SPDF.r27sso.R27SsoModels.ImmutableAuditEntry;
import stirling.software.SPDF.r27sso.R27SsoModels.R27SsoException;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimProvisionRequest;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimUserRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.SsoConnectionRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.UpdateSsoConnectionRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core domain service for R43-F27: SAML/OIDC SSO configuration with strict HTTPS/SSRF validation,
 * SCIM 2.0 user provisioning, SHA-256 hash-chained immutable audit logging, per-tenant adaptive
 * token-bucket rate limiting, and CloudEvents 1.0 SSE fan-out.
 */
@Service
public class R27SsoService {

    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.sso_saml_oidc_scim_immutable_audit_log.v1";
    public static final String CLOUD_EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/sso-saml-oidc-scim-immutable-audit-log";

    public static final Set<String> ALLOWED_PROVIDERS = Set.of("SAML", "OIDC");
    public static final Set<String> ALLOWED_STATUSES = Set.of("ACTIVE", "DISABLED", "PENDING");
    public static final Set<String> ALLOWED_SCIM_ROLES =
            Set.of("VIEWER", "READER", "USER", "OPERATOR", "EDITOR", "ADMIN", "OWNER");

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern IPV4_PATTERN =
            Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final long DEFAULT_BUCKET_CAPACITY = 60L;
    private static final double DEFAULT_REFILL_PER_SECOND = 1.0;

    private final R27SsoRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long rateLimitCapacity;
    private final double rateLimitRefillPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> bucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R27SsoService(R27SsoRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R27SsoService(
            R27SsoRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            long rateLimitCapacity,
            double rateLimitRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1L, rateLimitCapacity);
        this.rateLimitRefillPerSecond = Math.max(0.001, rateLimitRefillPerSecond);
    }

    public CreateSsoOutcome createConnection(
            PlatformAuthPrincipal principal,
            String idempotencyKey,
            CreateSsoConnectionRequest request) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new R27SsoException(400, "INVALID_REQUEST", "Request body is required", false);
        }
        String providerType = validateProviderType(request.providerType());
        String issuerUrl = validateHttpsIssuerUrl(request.issuerUrl());
        String clientId =
                requireNonBlank(request.clientId(), "INVALID_CLIENT_ID", "clientId is required");
        boolean scimEnabled = Boolean.TRUE.equals(request.scimEnabled());
        Map<String, String> roleMapping = validateRoleMapping(request.roleMapping());

        String normalizedKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto-" + UUID.randomUUID()
                        : idempotencyKey.trim();
        String payloadSha256 =
                computePayloadHash(
                        providerType, issuerUrl, clientId, scimEnabled, roleMapping, "ACTIVE");
        Instant now = clock.instant();
        String id = "sso_" + UUID.randomUUID().toString().replace("-", "");

        SsoConnectionRecord candidate =
                new SsoConnectionRecord(
                        id,
                        principal.tenantId(),
                        normalizedKey,
                        providerType,
                        issuerUrl,
                        clientId,
                        scimEnabled,
                        roleMapping,
                        "ACTIVE",
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        CreateSsoOutcome outcome = repository.insertIdempotent(candidate);
        if (!outcome.replayed()) {
            Map<String, Object> auditDetails = new LinkedHashMap<>();
            auditDetails.put("providerType", providerType);
            auditDetails.put("issuerUrl", issuerUrl);
            auditDetails.put("clientId", clientId);
            auditDetails.put("scimEnabled", scimEnabled);
            ImmutableAuditEntry auditEntry =
                    repository.appendAuditEntry(
                            principal.tenantId(),
                            outcome.record().id(),
                            "CONNECTION_CREATED",
                            principal.principalId(),
                            toJson(auditDetails),
                            now,
                            R27SsoService::computeAuditHash);

            Map<String, Object> eventData = new LinkedHashMap<>();
            eventData.put("event", "CONNECTION_CREATED");
            eventData.put("connectionId", outcome.record().id());
            eventData.put("providerType", providerType);
            eventData.put("auditEntryHash", auditEntry.entryHash());
            publishCloudEvent(principal.tenantId(), outcome.record().id(), eventData);
        }
        return outcome;
    }

    public List<SsoConnectionRecord> listConnections(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        return repository.listByTenant(principal.tenantId());
    }

    public SsoConnectionRecord getConnection(PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        return repository
                .findById(principal.tenantId(), id)
                .orElseThrow(
                        () ->
                                new R27SsoException(
                                        404, "NOT_FOUND", "SSO connection not found", false));
    }

    public SsoConnectionRecord updateConnection(
            PlatformAuthPrincipal principal,
            String id,
            UpdateSsoConnectionRequest request,
            Long headerVersion) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new R27SsoException(400, "INVALID_REQUEST", "Request body is required", false);
        }
        Long expectedVersion =
                request.expectedVersion() != null ? request.expectedVersion() : headerVersion;
        if (expectedVersion == null || expectedVersion < 1L) {
            throw new R27SsoException(
                    400,
                    "MISSING_EXPECTED_VERSION",
                    "expectedVersion (or If-Match header) is required for optimistic locking",
                    false);
        }
        SsoConnectionRecord existing =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new R27SsoException(
                                                404,
                                                "NOT_FOUND",
                                                "SSO connection not found",
                                                false));

        String issuerUrl =
                request.issuerUrl() != null
                        ? validateHttpsIssuerUrl(request.issuerUrl())
                        : existing.issuerUrl();
        String clientId =
                request.clientId() != null
                        ? requireNonBlank(
                                request.clientId(),
                                "INVALID_CLIENT_ID",
                                "clientId must not be blank")
                        : existing.clientId();
        boolean scimEnabled =
                request.scimEnabled() != null ? request.scimEnabled() : existing.scimEnabled();
        Map<String, String> roleMapping =
                request.roleMapping() != null
                        ? validateRoleMapping(request.roleMapping())
                        : existing.roleMapping();
        String status =
                request.status() != null ? validateStatus(request.status()) : existing.status();

        String payloadSha256 =
                computePayloadHash(
                        existing.providerType(),
                        issuerUrl,
                        clientId,
                        scimEnabled,
                        roleMapping,
                        status);
        Instant now = clock.instant();

        SsoConnectionRecord updated =
                repository.updateOptimistic(
                        principal.tenantId(),
                        id,
                        expectedVersion,
                        issuerUrl,
                        clientId,
                        scimEnabled,
                        roleMapping,
                        status,
                        payloadSha256,
                        now);

        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("version", updated.version());
        auditDetails.put("issuerUrl", updated.issuerUrl());
        auditDetails.put("scimEnabled", updated.scimEnabled());
        auditDetails.put("status", updated.status());
        ImmutableAuditEntry auditEntry =
                repository.appendAuditEntry(
                        principal.tenantId(),
                        updated.id(),
                        "CONNECTION_UPDATED",
                        principal.principalId(),
                        toJson(auditDetails),
                        now,
                        R27SsoService::computeAuditHash);

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("event", "CONNECTION_UPDATED");
        eventData.put("connectionId", updated.id());
        eventData.put("version", updated.version());
        eventData.put("auditEntryHash", auditEntry.entryHash());
        publishCloudEvent(principal.tenantId(), updated.id(), eventData);

        return updated;
    }

    public ScimUserRecord provisionScimUser(
            PlatformAuthPrincipal principal, String connectionId, ScimProvisionRequest request) {
        enforceRateLimit(principal.tenantId());
        if (request == null) {
            throw new R27SsoException(400, "INVALID_REQUEST", "Request body is required", false);
        }
        SsoConnectionRecord connection =
                repository
                        .findById(principal.tenantId(), connectionId)
                        .orElseThrow(
                                () ->
                                        new R27SsoException(
                                                404,
                                                "NOT_FOUND",
                                                "SSO connection not found",
                                                false));
        if (!connection.scimEnabled()) {
            throw new R27SsoException(
                    400,
                    "SCIM_DISABLED",
                    "SCIM 2.0 provisioning is disabled on this connection",
                    false);
        }
        String externalId =
                requireNonBlank(
                        request.externalId(), "INVALID_EXTERNAL_ID", "SCIM externalId is required");
        String email = validateEmail(request.email());
        String displayName =
                requireNonBlank(
                        request.displayName(),
                        "INVALID_DISPLAY_NAME",
                        "SCIM displayName is required");
        String role = validateScimRole(request.role());
        boolean active = request.active() == null || request.active();

        Instant now = clock.instant();
        ScimUserRecord user =
                new ScimUserRecord(
                        "scim_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        connectionId,
                        externalId,
                        email,
                        displayName,
                        role,
                        active,
                        now);
        repository.saveScimUser(user);

        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("scimUserId", user.id());
        auditDetails.put("externalId", externalId);
        auditDetails.put("email", email);
        auditDetails.put("role", role);
        auditDetails.put("active", active);
        ImmutableAuditEntry auditEntry =
                repository.appendAuditEntry(
                        principal.tenantId(),
                        connectionId,
                        "SCIM_USER_PROVISIONED",
                        principal.principalId(),
                        toJson(auditDetails),
                        now,
                        R27SsoService::computeAuditHash);

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("event", "SCIM_USER_PROVISIONED");
        eventData.put("connectionId", connectionId);
        eventData.put("scimUserId", user.id());
        eventData.put("role", role);
        eventData.put("auditEntryHash", auditEntry.entryHash());
        publishCloudEvent(principal.tenantId(), connectionId, eventData);

        return user;
    }

    public void deleteConnection(PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        Optional<SsoConnectionRecord> existing = repository.findById(principal.tenantId(), id);
        if (existing.isEmpty()) {
            throw new R27SsoException(404, "NOT_FOUND", "SSO connection not found", false);
        }
        boolean deleted = repository.deleteById(principal.tenantId(), id);
        if (!deleted) {
            throw new R27SsoException(404, "NOT_FOUND", "SSO connection not found", false);
        }
        Instant now = clock.instant();
        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("providerType", existing.get().providerType());
        auditDetails.put("issuerUrl", existing.get().issuerUrl());
        auditDetails.put("auditPreserved", true);
        ImmutableAuditEntry auditEntry =
                repository.appendAuditEntry(
                        principal.tenantId(),
                        id,
                        "CONNECTION_DELETED",
                        principal.principalId(),
                        toJson(auditDetails),
                        now,
                        R27SsoService::computeAuditHash);

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("event", "CONNECTION_DELETED");
        eventData.put("connectionId", id);
        eventData.put("auditEntryHash", auditEntry.entryHash());
        publishCloudEvent(principal.tenantId(), id, eventData);
    }

    public List<ImmutableAuditEntry> listAuditEntries(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        return repository.listAuditEntries(principal.tenantId());
    }

    public AuditChainVerification verifyAuditChain(String tenantId) {
        List<ImmutableAuditEntry> entries = repository.listAuditEntries(tenantId);
        if (entries.isEmpty()) {
            return new AuditChainVerification(
                    tenantId, true, 0, R27SsoRepository.GENESIS_HASH, null);
        }
        String expectedPrevHash = R27SsoRepository.GENESIS_HASH;
        long expectedSeq = 1L;
        for (ImmutableAuditEntry entry : entries) {
            if (entry.sequenceNum() != expectedSeq) {
                return new AuditChainVerification(
                        tenantId,
                        false,
                        entries.size(),
                        entry.entryHash(),
                        "Sequence gap at entry " + entry.id());
            }
            if (!constantTimeEquals(expectedPrevHash, entry.prevHash())) {
                return new AuditChainVerification(
                        tenantId,
                        false,
                        entries.size(),
                        entry.entryHash(),
                        "Broken prev_hash link at sequence " + entry.sequenceNum());
            }
            String recomputed =
                    computeAuditHash(
                            entry.prevHash(),
                            entry.tenantId(),
                            entry.action(),
                            entry.actor(),
                            entry.createdAt());
            if (!constantTimeEquals(recomputed, entry.entryHash())) {
                return new AuditChainVerification(
                        tenantId,
                        false,
                        entries.size(),
                        entry.entryHash(),
                        "Hash mismatch at sequence " + entry.sequenceNum());
            }
            expectedPrevHash = entry.entryHash();
            expectedSeq++;
        }
        return new AuditChainVerification(tenantId, true, entries.size(), expectedPrevHash, null);
    }

    public SseEmitter subscribeSse(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        SseEmitter emitter = new SseEmitter(300_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(
                        principal.tenantId(), k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        CloudEventEnvelope connectedEvent =
                buildCloudEvent(
                        principal.tenantId(),
                        Map.of("event", "STREAM_CONNECTED", "tenantId", principal.tenantId()));
        try {
            emitter.send(SseEmitter.event().name(CLOUD_EVENT_TYPE).data(connectedEvent));
        } catch (IOException ex) {
            list.remove(emitter);
        }
        return emitter;
    }

    public static String computeAuditHash(
            String prevHash, String tenantId, String action, String actor, Instant timestamp) {
        String canonical =
                prevHash + ":" + tenantId + ":" + action + ":" + actor + ":" + timestamp.toString();
        return sha256Hex(canonical);
    }

    public static String sha256Hex(String input) {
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

    // ---- Validation helpers ----

    private String validateProviderType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R27SsoException(
                    400, "INVALID_PROVIDER_TYPE", "providerType must be SAML or OIDC", false);
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PROVIDERS.contains(normalized)) {
            throw new R27SsoException(
                    400, "INVALID_PROVIDER_TYPE", "Unsupported providerType: " + raw, false);
        }
        return normalized;
    }

    private String validateStatus(String raw) {
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_STATUSES.contains(normalized)) {
            throw new R27SsoException(
                    400, "INVALID_STATUS", "Unsupported connection status: " + raw, false);
        }
        return normalized;
    }

    private String validateHttpsIssuerUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new R27SsoException(400, "INVALID_ISSUER_URL", "issuerUrl is required", false);
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            throw new R27SsoException(
                    400, "INVALID_ISSUER_URL", "Malformed issuerUrl syntax", false);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            throw new R27SsoException(
                    400, "INSECURE_ISSUER_URL", "issuerUrl must use https:// scheme", false);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new R27SsoException(
                    400, "INVALID_ISSUER_URL", "issuerUrl must include a valid host", false);
        }
        if (isBlockedSsrfHost(host)) {
            throw new R27SsoException(
                    400,
                    "SSRF_TARGET_BLOCKED",
                    "issuerUrl host targets a forbidden loopback, private, or metadata address",
                    false);
        }
        return trimmed;
    }

    private static boolean isBlockedSsrfHost(String rawHost) {
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.equals("localhost")
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.equals("metadata.google.internal")
                || host.equals("::1")
                || host.equals("::")
                || host.equals("0:0:0:0:0:0:0:1")
                || host.startsWith("fe80:")
                || host.startsWith("fc")
                || host.startsWith("fd")
                || host.startsWith("::ffff:127.")
                || host.startsWith("::ffff:10.")
                || host.startsWith("::ffff:192.168.")
                || host.startsWith("::ffff:169.254.")) {
            return true;
        }
        var matcher = IPV4_PATTERN.matcher(host);
        if (matcher.matches()) {
            int o1 = Integer.parseInt(matcher.group(1));
            int o2 = Integer.parseInt(matcher.group(2));
            int o3 = Integer.parseInt(matcher.group(3));
            int o4 = Integer.parseInt(matcher.group(4));
            if (o1 > 255 || o2 > 255 || o3 > 255 || o4 > 255) {
                return true;
            }
            if (o1 == 0 || o1 == 10 || o1 == 127) {
                return true;
            }
            if (o1 == 169 && o2 == 254) {
                return true;
            }
            if (o1 == 172 && o2 >= 16 && o2 <= 31) {
                return true;
            }
            if (o1 == 192 && o2 == 168) {
                return true;
            }
            if (o1 == 100 && o2 >= 64 && o2 <= 127) {
                return true;
            }
        }
        return false;
    }

    private String validateEmail(String raw) {
        if (raw == null || raw.isBlank() || !EMAIL_PATTERN.matcher(raw.trim()).matches()) {
            throw new R27SsoException(
                    400, "INVALID_EMAIL", "Valid SCIM user email address is required", false);
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private String validateScimRole(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R27SsoException(400, "INVALID_ROLE", "SCIM role is required", false);
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_SCIM_ROLES.contains(normalized)) {
            throw new R27SsoException(
                    400, "INVALID_ROLE", "SCIM role not in allowlist: " + raw, false);
        }
        return normalized;
    }

    private Map<String, String> validateRoleMapping(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String group =
                    requireNonBlank(
                            entry.getKey(),
                            "INVALID_ROLE_MAPPING",
                            "Role mapping key cannot be blank");
            String role = validateScimRole(entry.getValue());
            normalized.put(group, role);
        }
        return normalized;
    }

    private static String requireNonBlank(String value, String code, String message) {
        if (value == null || value.isBlank()) {
            throw new R27SsoException(400, code, message, false);
        }
        return value.trim();
    }

    private String computePayloadHash(
            String providerType,
            String issuerUrl,
            String clientId,
            boolean scimEnabled,
            Map<String, String> roleMapping,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("providerType", providerType);
        canonical.put("issuerUrl", issuerUrl);
        canonical.put("clientId", clientId);
        canonical.put("scimEnabled", scimEnabled);
        canonical.put("roleMapping", new TreeMap<>(roleMapping == null ? Map.of() : roleMapping));
        canonical.put("status", status);
        return sha256Hex(toJson(canonical));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON payload", ex);
        }
    }

    private void enforceRateLimit(String tenantId) {
        TokenBucket bucket =
                bucketsByTenant.computeIfAbsent(
                        tenantId,
                        k ->
                                new TokenBucket(
                                        rateLimitCapacity,
                                        rateLimitRefillPerSecond,
                                        clock.millis()));
        if (!bucket.tryConsume(clock.millis())) {
            throw new R27SsoException(
                    429,
                    "RATE_LIMIT_EXCEEDED",
                    "Per-tenant request rate limit exceeded; retry later",
                    true);
        }
    }

    private CloudEventEnvelope buildCloudEvent(String subject, Map<String, Object> data) {
        return new CloudEventEnvelope(
                "1.0",
                "ce_" + UUID.randomUUID().toString().replace("-", ""),
                CLOUD_EVENT_SOURCE,
                CLOUD_EVENT_TYPE,
                subject,
                clock.instant().toString(),
                "application/json",
                data);
    }

    private void publishCloudEvent(String tenantId, String subject, Map<String, Object> data) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope = buildCloudEvent(subject, data);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(CLOUD_EVENT_TYPE).data(envelope));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static final class TokenBucket {
        private final long capacity;
        private final double refillPerMillis;
        private double tokens;
        private long lastRefillMillis;

        private TokenBucket(long capacity, double refillPerSecond, long nowMillis) {
            this.capacity = capacity;
            this.refillPerMillis = refillPerSecond / 1000.0;
            this.tokens = capacity;
            this.lastRefillMillis = nowMillis;
        }

        private synchronized boolean tryConsume(long nowMillis) {
            if (nowMillis > lastRefillMillis) {
                double added = (nowMillis - lastRefillMillis) * refillPerMillis;
                tokens = Math.min(capacity, tokens + added);
                lastRefillMillis = nowMillis;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
