package stirling.software.SPDF.r39desktop;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r39desktop.R39DesktopModels.ApiErrorException;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CloudEventEnvelope;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CreateReleaseRequest;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CreateReleaseResult;
import stirling.software.SPDF.r39desktop.R39DesktopModels.DesktopReleaseRecord;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UpdateReleaseRequest;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UsageEntry;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UsageSummaryResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production domain service for R43-F39 Standalone Desktop Application. Enforces HTTPS-only
 * artifact URLs, SHA-256 hex digests, strict SemVer, HMAC-SHA256 signature sealing with
 * constant-time verification, idempotency replay/conflict checks, optimistic locking, per-tenant
 * adaptive token-bucket rate limiting, sliding-window circuit breaker, immutable usage ledger, and
 * CloudEvents 1.0 SSE broadcasting.
 */
@Service
public class R39DesktopService {

    public static final String EVENT_SOURCE = "/api/v2/rj_stirling_pdf/desktop-app";
    public static final String EVENT_CONNECTED = "io.stirlingpdf.desktop.stream.connected.v1";
    public static final String EVENT_RELEASE_CREATED = "io.stirlingpdf.desktop.release.created.v1";
    public static final String EVENT_RELEASE_REPLAYED =
            "io.stirlingpdf.desktop.release.replayed.v1";
    public static final String EVENT_RELEASE_UPDATED = "io.stirlingpdf.desktop.release.updated.v1";
    public static final String EVENT_RELEASE_DELETED = "io.stirlingpdf.desktop.release.deleted.v1";

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Set<String> ALLOWED_PLATFORMS =
            Set.of("MACOS_ARM64", "MACOS_X64", "WINDOWS_X64", "LINUX_APPIMAGE", "LINUX_DEB");
    private static final Set<String> ALLOWED_CHANNELS = Set.of("STABLE", "BETA", "CANARY");
    private static final Set<String> ALLOWED_STATUSES = Set.of("PUBLISHED", "STAGED", "REVOKED");
    private static final Pattern SEMVER_PATTERN =
            Pattern.compile(
                    "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)"
                            + "(?:-((?:0|[1-9]\\d*|\\d*[a-zA-Z-][0-9a-zA-Z-]*)"
                            + "(?:\\.(?:0|[1-9]\\d*|\\d*[a-zA-Z-][0-9a-zA-Z-]*))*))?"
                            + "(?:\\+([0-9a-zA-Z-]+(?:\\.[0-9a-zA-Z-]+)*))?$");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private static final int CB_FAILURE_THRESHOLD = 5;
    private static final Duration CB_WINDOW = Duration.ofSeconds(30);
    private static final Duration CB_OPEN_DURATION = Duration.ofSeconds(30);
    private static final int DEFAULT_RATE_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SECOND = 1.0;

    private final R39DesktopRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final Clock clock;
    private final int rateCapacity;
    private final double refillPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitBreakerState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmittersByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<CloudEventEnvelope>>
            recentEventsByTenant = new ConcurrentHashMap<>();

    @Autowired
    public R39DesktopService(
            R39DesktopRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r39.desktop.hmac-secret:${STIRLING_R39_DESKTOP_HMAC_SECRET:}}")
                    String configuredHmacSecret) {
        this(
                repository,
                objectMapper,
                resolveHmacKey(configuredHmacSecret),
                Clock.systemUTC(),
                DEFAULT_RATE_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R39DesktopService(
            R39DesktopRepository repository,
            ObjectMapper objectMapper,
            String hmacSecret,
            Clock clock,
            int rateCapacity,
            double refillPerSecond) {
        this(
                repository,
                objectMapper,
                resolveHmacKey(hmacSecret),
                clock,
                rateCapacity,
                refillPerSecond);
    }

    private R39DesktopService(
            R39DesktopRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            Clock clock,
            int rateCapacity,
            double refillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.hmacKey = hmacKey.clone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateCapacity = Math.max(1, rateCapacity);
        this.refillPerSecond = Math.max(0.01, refillPerSecond);
    }

    public CreateReleaseResult createRelease(
            PlatformAuthPrincipal principal, String idempotencyKey, CreateReleaseRequest request) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        if (request == null) {
            throw new ApiErrorException(400, "MISSING_BODY", "Request body is required");
        }
        String normalizedIdemKey = normalizeIdempotencyKey(idempotencyKey);
        String platform = normalizePlatform(request.platformTarget());
        String channel = normalizeChannel(request.releaseChannel());
        String semver = normalizeSemver(request.semver());
        String minOs = normalizeMinOsVersion(request.minOsVersion());
        String artifactUrl = normalizeHttpsUrl(request.artifactUrl());
        String artifactSha256 = normalizeSha256(request.artifactSha256());
        String status =
                (request.status() == null || request.status().isBlank())
                        ? "STAGED"
                        : normalizeStatus(request.status());

        String payloadSha256 =
                computePayloadSha256(
                        platform, channel, semver, minOs, artifactUrl, artifactSha256, status);

        try {
            Optional<DesktopReleaseRecord> existingOpt =
                    repository.findByIdempotencyKey(tenantId, normalizedIdemKey);
            if (existingOpt.isPresent()) {
                DesktopReleaseRecord existing = existingOpt.get();
                if (MessageDigest.isEqual(
                        existing.payloadSha256().getBytes(StandardCharsets.UTF_8),
                        payloadSha256.getBytes(StandardCharsets.UTF_8))) {
                    recordUsage(
                            tenantId,
                            existing.id(),
                            "CREATE_REPLAY",
                            principal,
                            normalizedIdemKey,
                            200,
                            EVENT_RELEASE_REPLAYED);
                    return new CreateReleaseResult(existing, true);
                }
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key was already used with a different release payload");
            }

            Instant now = clock.instant();
            String id = "rel_" + UUID.randomUUID().toString().replace("-", "");
            String signatureHmac =
                    computeSignatureHmac(
                            tenantId,
                            platform,
                            channel,
                            semver,
                            minOs,
                            artifactUrl,
                            artifactSha256,
                            status,
                            payloadSha256);

            DesktopReleaseRecord toInsert =
                    new DesktopReleaseRecord(
                            id,
                            tenantId,
                            normalizedIdemKey,
                            platform,
                            channel,
                            semver,
                            minOs,
                            artifactUrl,
                            artifactSha256,
                            signatureHmac,
                            status,
                            payloadSha256,
                            1L,
                            principal.principalId(),
                            now,
                            now);

            DesktopReleaseRecord created = repository.insert(toInsert);
            recordSuccess(tenantId);
            recordUsage(
                    tenantId,
                    created.id(),
                    "CREATE",
                    principal,
                    normalizedIdemKey,
                    201,
                    EVENT_RELEASE_CREATED);
            broadcastReleaseEvent(tenantId, EVENT_RELEASE_CREATED, created);
            return new CreateReleaseResult(created, false);
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordTenantFailure(tenantId);
            throw ex;
        }
    }

    public List<DesktopReleaseRecord> listReleases(
            PlatformAuthPrincipal principal,
            String status,
            String platformTarget,
            String releaseChannel,
            Integer limit,
            Integer offset) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        String normStatus = (status == null || status.isBlank()) ? null : normalizeStatus(status);
        String normPlatform =
                (platformTarget == null || platformTarget.isBlank())
                        ? null
                        : normalizePlatform(platformTarget);
        String normChannel =
                (releaseChannel == null || releaseChannel.isBlank())
                        ? null
                        : normalizeChannel(releaseChannel);
        int clampedLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        int clampedOffset = offset == null ? 0 : Math.max(0, offset);

        try {
            List<DesktopReleaseRecord> items =
                    repository.listByTenant(
                            tenantId,
                            normStatus,
                            normPlatform,
                            normChannel,
                            clampedLimit,
                            clampedOffset);
            recordSuccess(tenantId);
            recordUsage(
                    tenantId,
                    null,
                    "LIST",
                    principal,
                    null,
                    200,
                    "io.stirlingpdf.desktop.release.listed.v1");
            return items;
        } catch (RuntimeException ex) {
            recordTenantFailure(tenantId);
            throw ex;
        }
    }

    public DesktopReleaseRecord getRelease(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        String releaseId = normalizeId(id);
        try {
            DesktopReleaseRecord record =
                    repository
                            .findById(tenantId, releaseId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "RELEASE_NOT_FOUND",
                                                    "Desktop release not found"));
            recordSuccess(tenantId);
            recordUsage(
                    tenantId,
                    record.id(),
                    "GET",
                    principal,
                    null,
                    200,
                    "io.stirlingpdf.desktop.release.read.v1");
            return record;
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordTenantFailure(tenantId);
            throw ex;
        }
    }

    public DesktopReleaseRecord updateRelease(
            PlatformAuthPrincipal principal,
            String id,
            Long headerVersion,
            UpdateReleaseRequest request) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        String releaseId = normalizeId(id);
        if (request == null) {
            throw new ApiErrorException(400, "MISSING_BODY", "Request body is required");
        }
        Long expectedVersion = headerVersion != null ? headerVersion : request.expectedVersion();
        if (expectedVersion == null || expectedVersion < 1) {
            throw new ApiErrorException(
                    400,
                    "MISSING_EXPECTED_VERSION",
                    "If-Match header or expectedVersion >= 1 is required for optimistic locking");
        }

        try {
            DesktopReleaseRecord existing =
                    repository
                            .findById(tenantId, releaseId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "RELEASE_NOT_FOUND",
                                                    "Desktop release not found"));

            if (existing.version() != expectedVersion) {
                throw new ApiErrorException(
                        409,
                        "VERSION_CONFLICT",
                        "Stale version "
                                + expectedVersion
                                + "; current version is "
                                + existing.version());
            }

            String minOs =
                    (request.minOsVersion() == null || request.minOsVersion().isBlank())
                            ? existing.minOsVersion()
                            : normalizeMinOsVersion(request.minOsVersion());
            String artifactUrl =
                    (request.artifactUrl() == null || request.artifactUrl().isBlank())
                            ? existing.artifactUrl()
                            : normalizeHttpsUrl(request.artifactUrl());
            String artifactSha256 =
                    (request.artifactSha256() == null || request.artifactSha256().isBlank())
                            ? existing.artifactSha256()
                            : normalizeSha256(request.artifactSha256());
            String status =
                    (request.status() == null || request.status().isBlank())
                            ? existing.status()
                            : normalizeStatus(request.status());

            String payloadSha256 =
                    computePayloadSha256(
                            existing.platformTarget(),
                            existing.releaseChannel(),
                            existing.semver(),
                            minOs,
                            artifactUrl,
                            artifactSha256,
                            status);
            String signatureHmac =
                    computeSignatureHmac(
                            tenantId,
                            existing.platformTarget(),
                            existing.releaseChannel(),
                            existing.semver(),
                            minOs,
                            artifactUrl,
                            artifactSha256,
                            status,
                            payloadSha256);

            Instant now = clock.instant();
            DesktopReleaseRecord updated =
                    repository
                            .updateWithOptimisticLock(
                                    tenantId,
                                    releaseId,
                                    expectedVersion,
                                    minOs,
                                    artifactUrl,
                                    artifactSha256,
                                    signatureHmac,
                                    status,
                                    payloadSha256,
                                    now)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    409,
                                                    "VERSION_CONFLICT",
                                                    "Concurrent modification detected during release update"));

            recordSuccess(tenantId);
            recordUsage(
                    tenantId, updated.id(), "UPDATE", principal, null, 200, EVENT_RELEASE_UPDATED);
            broadcastReleaseEvent(tenantId, EVENT_RELEASE_UPDATED, updated);
            return updated;
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordTenantFailure(tenantId);
            throw ex;
        }
    }

    public void deleteRelease(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        String releaseId = normalizeId(id);
        try {
            boolean deleted = repository.deleteById(tenantId, releaseId);
            if (!deleted) {
                throw new ApiErrorException(404, "RELEASE_NOT_FOUND", "Desktop release not found");
            }
            recordSuccess(tenantId);
            recordUsage(tenantId, releaseId, "DELETE", principal, null, 204, EVENT_RELEASE_DELETED);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", releaseId);
            payload.put("tenantId", tenantId);
            payload.put("deleted", true);
            broadcastEvent(tenantId, EVENT_RELEASE_DELETED, releaseId, payload);
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordTenantFailure(tenantId);
            throw ex;
        }
    }

    public UsageSummaryResponse getUsageSummary(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        int clampedLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        try {
            UsageSummaryResponse summary = repository.summarizeUsage(tenantId, clampedLimit);
            recordSuccess(tenantId);
            return summary;
        } catch (RuntimeException ex) {
            recordTenantFailure(tenantId);
            throw ex;
        }
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        checkGuardrails(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(30).toMillis());
        CopyOnWriteArrayList<SseEmitter> tenantEmitters =
                sseEmittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        tenantEmitters.add(emitter);
        Runnable cleanup = () -> tenantEmitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        CloudEventEnvelope connected =
                new CloudEventEnvelope(
                        "1.0",
                        UUID.randomUUID().toString(),
                        EVENT_SOURCE,
                        EVENT_CONNECTED,
                        tenantId,
                        clock.instant().toString(),
                        "application/json",
                        Map.of("tenantId", tenantId, "status", "connected"));
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(connected.id())
                            .name(connected.type())
                            .data(objectMapper.writeValueAsString(connected)));
        } catch (IOException | JacksonException ex) {
            cleanup.run();
        }
        return emitter;
    }

    public List<CloudEventEnvelope> getRecentEvents(String tenantId) {
        return List.copyOf(
                recentEventsByTenant.getOrDefault(tenantId, new CopyOnWriteArrayList<>()));
    }

    public boolean verifySignature(DesktopReleaseRecord record) {
        if (record == null || record.signatureHmac() == null) {
            return false;
        }
        String expectedPayloadSha256 =
                computePayloadSha256(
                        record.platformTarget(),
                        record.releaseChannel(),
                        record.semver(),
                        record.minOsVersion(),
                        record.artifactUrl(),
                        record.artifactSha256(),
                        record.status());
        String expectedHmac =
                computeSignatureHmac(
                        record.tenantId(),
                        record.platformTarget(),
                        record.releaseChannel(),
                        record.semver(),
                        record.minOsVersion(),
                        record.artifactUrl(),
                        record.artifactSha256(),
                        record.status(),
                        expectedPayloadSha256);
        return MessageDigest.isEqual(
                        expectedPayloadSha256.getBytes(StandardCharsets.UTF_8),
                        record.payloadSha256().getBytes(StandardCharsets.UTF_8))
                && MessageDigest.isEqual(
                        expectedHmac.getBytes(StandardCharsets.UTF_8),
                        record.signatureHmac().getBytes(StandardCharsets.UTF_8));
    }

    public void recordTenantFailure(String tenantId) {
        CircuitBreakerState cb =
                circuitBreakers.computeIfAbsent(tenantId, k -> new CircuitBreakerState());
        cb.recordFailure(clock.instant());
    }

    public void resetTenantCircuit(String tenantId) {
        circuitBreakers.remove(tenantId);
    }

    private void recordSuccess(String tenantId) {
        CircuitBreakerState cb = circuitBreakers.get(tenantId);
        if (cb != null) {
            cb.recordSuccess();
        }
    }

    private void checkGuardrails(String tenantId) {
        Instant now = clock.instant();
        CircuitBreakerState cb = circuitBreakers.get(tenantId);
        if (cb != null && cb.isOpen(now)) {
            throw new ApiErrorException(
                    503,
                    "CIRCUIT_BREAKER_OPEN",
                    "Service temporarily unavailable for tenant due to repeated failures",
                    true);
        }
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId, k -> new TokenBucket(rateCapacity, refillPerSecond, now));
        if (!bucket.tryConsume(now)) {
            throw new ApiErrorException(
                    429,
                    "RATE_LIMIT_EXCEEDED",
                    "Adaptive tenant rate limit exceeded; retry shortly",
                    true);
        }
    }

    private void recordUsage(
            String tenantId,
            String releaseId,
            String operation,
            PlatformAuthPrincipal principal,
            String idempotencyKey,
            int httpStatus,
            String eventType) {
        String corrId =
                (principal.correlationId() == null || principal.correlationId().isBlank())
                        ? UUID.randomUUID().toString()
                        : principal.correlationId();
        UsageEntry entry =
                new UsageEntry(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        releaseId,
                        operation,
                        principal.principalId(),
                        idempotencyKey,
                        httpStatus,
                        eventType,
                        corrId,
                        clock.instant());
        repository.recordUsage(entry);
    }

    private void broadcastReleaseEvent(
            String tenantId, String eventType, DesktopReleaseRecord record) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", record.id());
        data.put("tenantId", record.tenantId());
        data.put("platformTarget", record.platformTarget());
        data.put("releaseChannel", record.releaseChannel());
        data.put("semver", record.semver());
        data.put("status", record.status());
        data.put("version", record.version());
        data.put("payloadSha256", record.payloadSha256());
        data.put("signatureHmac", record.signatureHmac());
        broadcastEvent(tenantId, eventType, record.id(), data);
    }

    private void broadcastEvent(
            String tenantId, String eventType, String subject, Map<String, Object> data) {
        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        UUID.randomUUID().toString(),
                        EVENT_SOURCE,
                        eventType,
                        subject,
                        clock.instant().toString(),
                        "application/json",
                        data);
        CopyOnWriteArrayList<CloudEventEnvelope> history =
                recentEventsByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        history.add(envelope);
        while (history.size() > 100) {
            history.remove(0);
        }

        CopyOnWriteArrayList<SseEmitter> emitters = sseEmittersByTenant.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(envelope);
        } catch (JacksonException ex) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(envelope.id())
                                .name(envelope.type())
                                .data(serialized));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private String computePayloadSha256(
            String platformTarget,
            String releaseChannel,
            String semver,
            String minOsVersion,
            String artifactUrl,
            String artifactSha256,
            String status) {
        String canonical =
                String.join(
                        "|",
                        platformTarget,
                        releaseChannel,
                        semver,
                        minOsVersion,
                        artifactUrl,
                        artifactSha256,
                        status);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String computeSignatureHmac(
            String tenantId,
            String platformTarget,
            String releaseChannel,
            String semver,
            String minOsVersion,
            String artifactUrl,
            String artifactSha256,
            String status,
            String payloadSha256) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        platformTarget,
                        releaseChannel,
                        semver,
                        minOsVersion,
                        artifactUrl,
                        artifactSha256,
                        status,
                        payloadSha256);
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            byte[] signature = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(signature);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.trim().getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] generated = new byte[32];
        new SecureRandom().nextBytes(generated);
        return generated;
    }

    private static String normalizeId(String id) {
        if (id == null || id.isBlank() || id.trim().length() > 64) {
            throw new ApiErrorException(400, "INVALID_RELEASE_ID", "Release id must be 1-64 chars");
        }
        return id.trim();
    }

    private static String normalizeIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiErrorException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String trimmed = key.trim();
        if (trimmed.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 128 chars");
        }
        return trimmed;
    }

    private static String normalizePlatform(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(
                    422, "INVALID_PLATFORM_TARGET", "platformTarget is required");
        }
        String norm = value.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PLATFORMS.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_PLATFORM_TARGET", "Unsupported platformTarget: " + value);
        }
        return norm;
    }

    private static String normalizeChannel(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(
                    422, "INVALID_RELEASE_CHANNEL", "releaseChannel is required");
        }
        String norm = value.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_CHANNELS.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_RELEASE_CHANNEL", "Unsupported releaseChannel: " + value);
        }
        return norm;
    }

    private static String normalizeStatus(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(422, "INVALID_STATUS", "status is required");
        }
        String norm = value.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_STATUSES.contains(norm)) {
            throw new ApiErrorException(422, "INVALID_STATUS", "Unsupported status: " + value);
        }
        return norm;
    }

    private static String normalizeSemver(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(422, "INVALID_SEMVER", "semver is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() > 64 || !SEMVER_PATTERN.matcher(trimmed).matches()) {
            throw new ApiErrorException(
                    422, "INVALID_SEMVER", "semver must be valid Semantic Versioning 2.0.0");
        }
        return trimmed;
    }

    private static String normalizeMinOsVersion(String value) {
        if (value == null || value.isBlank() || value.trim().length() > 64) {
            throw new ApiErrorException(
                    422, "INVALID_MIN_OS_VERSION", "minOsVersion must be 1-64 chars");
        }
        return value.trim();
    }

    private static String normalizeHttpsUrl(String value) {
        if (value == null || value.isBlank() || value.trim().length() > 1024) {
            throw new ApiErrorException(
                    422, "INVALID_ARTIFACT_URL", "artifactUrl must be a valid HTTPS URL");
        }
        String trimmed = value.trim();
        try {
            URI uri = URI.create(trimmed);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getHost().isBlank()
                    || uri.getUserInfo() != null) {
                throw new ApiErrorException(
                        422,
                        "INVALID_ARTIFACT_URL",
                        "artifactUrl must use HTTPS with a valid host and no embedded credentials");
            }
            return uri.toString();
        } catch (IllegalArgumentException ex) {
            throw new ApiErrorException(422, "INVALID_ARTIFACT_URL", "artifactUrl is malformed");
        }
    }

    private static String normalizeSha256(String value) {
        if (value == null || !SHA256_HEX_PATTERN.matcher(value.trim()).matches()) {
            throw new ApiErrorException(
                    422,
                    "INVALID_ARTIFACT_SHA256",
                    "artifactSha256 must be a 64-character hexadecimal SHA-256 digest");
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static final class TokenBucket {
        private final int capacity;
        private final double refillPerSecond;
        private double tokens;
        private Instant lastRefill;

        private TokenBucket(int capacity, double refillPerSecond, Instant now) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefill = now;
        }

        private synchronized boolean tryConsume(Instant now) {
            long elapsedMillis = Math.max(0L, Duration.between(lastRefill, now).toMillis());
            if (elapsedMillis > 0) {
                double added = (elapsedMillis / 1000.0) * refillPerSecond;
                tokens = Math.min(capacity, tokens + added);
                lastRefill = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private static final class CircuitBreakerState {
        private final Deque<Instant> failures = new ArrayDeque<>();
        private Instant openUntil;

        private synchronized void recordFailure(Instant now) {
            pruneOld(now);
            failures.addLast(now);
            if (failures.size() >= CB_FAILURE_THRESHOLD) {
                openUntil = now.plus(CB_OPEN_DURATION);
                failures.clear();
            }
        }

        private synchronized void recordSuccess() {
            openUntil = null;
            failures.clear();
        }

        private synchronized boolean isOpen(Instant now) {
            if (openUntil == null) {
                return false;
            }
            if (now.isBefore(openUntil)) {
                return true;
            }
            openUntil = null;
            return false;
        }

        private void pruneOld(Instant now) {
            Instant cutoff = now.minus(CB_WINDOW);
            while (!failures.isEmpty() && failures.peekFirst().isBefore(cutoff)) {
                failures.removeFirst();
            }
        }
    }
}
