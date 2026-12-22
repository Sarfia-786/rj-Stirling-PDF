package stirling.software.SPDF.r38webapp;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r38webapp.R38WebAppModels.ApiErrorException;
import stirling.software.SPDF.r38webapp.R38WebAppModels.CloudEventEnvelope;
import stirling.software.SPDF.r38webapp.R38WebAppModels.CreateWebAppRequest;
import stirling.software.SPDF.r38webapp.R38WebAppModels.CreateWebAppResult;
import stirling.software.SPDF.r38webapp.R38WebAppModels.UpdateWebAppRequest;
import stirling.software.SPDF.r38webapp.R38WebAppModels.UsageEntry;
import stirling.software.SPDF.r38webapp.R38WebAppModels.UsageSummaryResponse;
import stirling.software.SPDF.r38webapp.R38WebAppModels.WebAppRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F38 (Standalone Web Application) enforcing HTTPS-only origins, SemVer
 * bundle validation, SHA-256 CSP policy & payload digests with constant-time comparison,
 * Idempotency-Key deduplication, optimistic locking, per-tenant sliding-window circuit breaker,
 * adaptive token-bucket rate limiter, immutable usage ledger, and CloudEvents 1.0 SSE streaming.
 */
@Service
public class R38WebAppService {

    public static final String EVENT_SOURCE = "/rj_stirling_pdf/standalone-web-application";
    public static final String EVENT_CREATED = "stirling.r38.webapp.created";
    public static final String EVENT_REPLAYED = "stirling.r38.webapp.replayed";
    public static final String EVENT_UPDATED = "stirling.r38.webapp.updated";
    public static final String EVENT_DELETED = "stirling.r38.webapp.deleted";
    public static final String EVENT_LISTED = "stirling.r38.webapp.listed";
    public static final String EVENT_FETCHED = "stirling.r38.webapp.fetched";
    public static final String EVENT_USAGE_VIEWED = "stirling.r38.webapp.usage_viewed";
    public static final String EVENT_STREAM_OPENED = "stirling.r38.webapp.stream_opened";

    private static final Pattern APP_SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{1,126}$");
    private static final Pattern SEMVER_PATTERN = Pattern.compile("^\\d+\\.\\d+\\.\\d+$");
    private static final Set<String> VALID_THEME_MODES = Set.of("LIGHT", "DARK", "SYSTEM");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "MAINTENANCE", "ARCHIVED");
    private static final HexFormat HEX = HexFormat.of();

    private static final int DEFAULT_BUCKET_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SECOND = 10.0;
    private static final int DEFAULT_FAILURE_THRESHOLD = 5;
    private static final Duration DEFAULT_FAILURE_WINDOW = Duration.ofSeconds(30);
    private static final Duration DEFAULT_CIRCUIT_OPEN_DURATION = Duration.ofSeconds(30);
    private static final long SSE_TIMEOUT_MS = 60_000L;

    private final R38WebAppRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int bucketCapacity;
    private final double refillPerSecond;
    private final int failureThreshold;
    private final Duration failureWindow;
    private final Duration circuitOpenDuration;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitBreakerState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R38WebAppService(R38WebAppRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND,
                DEFAULT_FAILURE_THRESHOLD,
                DEFAULT_FAILURE_WINDOW,
                DEFAULT_CIRCUIT_OPEN_DURATION);
    }

    public R38WebAppService(
            R38WebAppRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int bucketCapacity,
            double refillPerSecond,
            int failureThreshold,
            Duration failureWindow,
            Duration circuitOpenDuration) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
        this.refillPerSecond = Math.max(0.01, refillPerSecond);
        this.failureThreshold = Math.max(1, failureThreshold);
        this.failureWindow = Objects.requireNonNull(failureWindow, "failureWindow must not null");
        this.circuitOpenDuration =
                Objects.requireNonNull(circuitOpenDuration, "circuitOpenDuration must not be null");
    }

    public CreateWebAppResult createWebApp(
            PlatformAuthPrincipal principal, String idempotencyKey, CreateWebAppRequest request) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);
        checkCircuitBreaker(tenantId);

        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiErrorException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String cleanIdempotencyKey = idempotencyKey.trim();
        if (cleanIdempotencyKey.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 128 chars");
        }
        if (request == null) {
            throw new ApiErrorException(400, "INVALID_PAYLOAD", "Request body must not be empty");
        }

        String appSlug = validateAppSlug(request.appSlug());
        String customOrigin = validateHttpsOrigin(request.customOrigin());
        String bundleVersion = validateSemVer(request.bundleVersion());
        String themeMode = validateThemeMode(request.themeMode(), "SYSTEM");
        String status = validateStatus(request.status(), "ACTIVE");
        String cspPolicy = validateCspPolicy(request.cspPolicy());
        String cspPolicySha256 = sha256Hex(cspPolicy);
        List<String> enabledModules = normalizeModules(request.enabledModules());

        String payloadSha256 =
                computePayloadDigest(
                        appSlug,
                        customOrigin,
                        bundleVersion,
                        themeMode,
                        cspPolicySha256,
                        enabledModules,
                        status);

        Optional<WebAppRecord> existingOpt =
                safeDbCall(
                        tenantId,
                        () -> repository.findByIdempotencyKey(tenantId, cleanIdempotencyKey));
        if (existingOpt.isPresent()) {
            WebAppRecord existing = existingOpt.get();
            if (constantTimeEquals(existing.payloadSha256(), payloadSha256)) {
                recordUsageSafe(
                        tenantId,
                        existing.id(),
                        "CREATE_REPLAY",
                        principal.principalId(),
                        cleanIdempotencyKey,
                        200,
                        EVENT_REPLAYED,
                        correlationId);
                publishCloudEvent(
                        tenantId,
                        EVENT_REPLAYED,
                        existing.id(),
                        Map.of(
                                "id", existing.id(),
                                "appSlug", existing.appSlug(),
                                "replayed", true));
                return new CreateWebAppResult(existing, true);
            }
            recordUsageSafe(
                    tenantId,
                    existing.id(),
                    "CREATE_CONFLICT",
                    principal.principalId(),
                    cleanIdempotencyKey,
                    409,
                    EVENT_CREATED,
                    correlationId);
            throw new ApiErrorException(
                    409,
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key already used with a different payload digest");
        }

        Instant now = clock.instant();
        String id = "webapp_" + UUID.randomUUID().toString().replace("-", "");
        WebAppRecord record =
                new WebAppRecord(
                        id,
                        tenantId,
                        cleanIdempotencyKey,
                        appSlug,
                        customOrigin,
                        bundleVersion,
                        themeMode,
                        cspPolicySha256,
                        enabledModules,
                        status,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        WebAppRecord persisted = safeDbCall(tenantId, () -> repository.insert(record));
        recordUsageSafe(
                tenantId,
                persisted.id(),
                "CREATE",
                principal.principalId(),
                cleanIdempotencyKey,
                201,
                EVENT_CREATED,
                correlationId);
        publishCloudEvent(
                tenantId,
                EVENT_CREATED,
                persisted.id(),
                Map.of(
                        "id", persisted.id(),
                        "appSlug", persisted.appSlug(),
                        "bundleVersion", persisted.bundleVersion(),
                        "status", persisted.status(),
                        "version", persisted.version()));
        return new CreateWebAppResult(persisted, false);
    }

    public List<WebAppRecord> listWebApps(
            PlatformAuthPrincipal principal, String status, Integer limit, Integer offset) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);
        checkCircuitBreaker(tenantId);

        String normalizedStatus = null;
        if (status != null && !status.isBlank()) {
            normalizedStatus = validateStatus(status, null);
        }
        int safeLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
        int safeOffset = offset == null ? 0 : Math.max(offset, 0);

        String statusFilter = normalizedStatus;
        List<WebAppRecord> items =
                safeDbCall(
                        tenantId,
                        () ->
                                repository.listByTenant(
                                        tenantId, statusFilter, safeLimit, safeOffset));
        recordUsageSafe(
                tenantId,
                null,
                "LIST",
                principal.principalId(),
                null,
                200,
                EVENT_LISTED,
                correlationId);
        return items;
    }

    public WebAppRecord getWebApp(PlatformAuthPrincipal principal, String id) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);
        checkCircuitBreaker(tenantId);

        String cleanId = validateId(id);
        WebAppRecord record =
                safeDbCall(tenantId, () -> repository.findById(tenantId, cleanId))
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Standalone web app not found: " + cleanId));
        recordUsageSafe(
                tenantId,
                record.id(),
                "GET",
                principal.principalId(),
                null,
                200,
                EVENT_FETCHED,
                correlationId);
        return record;
    }

    public WebAppRecord updateWebApp(
            PlatformAuthPrincipal principal,
            String id,
            Long ifMatchVersion,
            UpdateWebAppRequest request) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);
        checkCircuitBreaker(tenantId);

        String cleanId = validateId(id);
        if (request == null) {
            throw new ApiErrorException(400, "INVALID_PAYLOAD", "Update body must not be empty");
        }

        Long expectedVersion = ifMatchVersion != null ? ifMatchVersion : request.expectedVersion();
        if (expectedVersion == null || expectedVersion < 1L) {
            throw new ApiErrorException(
                    400,
                    "MISSING_EXPECTED_VERSION",
                    "Optimistic lock version is required via If-Match or expectedVersion");
        }

        WebAppRecord existing =
                safeDbCall(tenantId, () -> repository.findById(tenantId, cleanId))
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Standalone web app not found: " + cleanId));

        if (existing.version() != expectedVersion) {
            recordUsageSafe(
                    tenantId,
                    existing.id(),
                    "UPDATE_CONFLICT",
                    principal.principalId(),
                    null,
                    409,
                    EVENT_UPDATED,
                    correlationId);
            throw new ApiErrorException(
                    409,
                    "VERSION_CONFLICT",
                    "Stale version "
                            + expectedVersion
                            + "; current version is "
                            + existing.version());
        }

        String customOrigin =
                request.customOrigin() == null
                        ? existing.customOrigin()
                        : validateHttpsOrigin(request.customOrigin());
        String bundleVersion =
                request.bundleVersion() == null
                        ? existing.bundleVersion()
                        : validateSemVer(request.bundleVersion());
        String themeMode =
                request.themeMode() == null
                        ? existing.themeMode()
                        : validateThemeMode(request.themeMode(), null);
        String cspPolicySha256 =
                request.cspPolicy() == null
                        ? existing.cspPolicySha256()
                        : sha256Hex(validateCspPolicy(request.cspPolicy()));
        List<String> enabledModules =
                request.enabledModules() == null
                        ? existing.enabledModules()
                        : normalizeModules(request.enabledModules());
        String status =
                request.status() == null
                        ? existing.status()
                        : validateStatus(request.status(), null);

        String payloadSha256 =
                computePayloadDigest(
                        existing.appSlug(),
                        customOrigin,
                        bundleVersion,
                        themeMode,
                        cspPolicySha256,
                        enabledModules,
                        status);

        WebAppRecord candidate =
                new WebAppRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.appSlug(),
                        customOrigin,
                        bundleVersion,
                        themeMode,
                        cspPolicySha256,
                        enabledModules,
                        status,
                        payloadSha256,
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        clock.instant());

        WebAppRecord updated =
                safeDbCall(
                                tenantId,
                                () ->
                                        repository.updateWithOptimisticLock(
                                                candidate, expectedVersion))
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                409,
                                                "VERSION_CONFLICT",
                                                "Concurrent update detected for web app: "
                                                        + cleanId));

        recordUsageSafe(
                tenantId,
                updated.id(),
                "UPDATE",
                principal.principalId(),
                null,
                200,
                EVENT_UPDATED,
                correlationId);
        publishCloudEvent(
                tenantId,
                EVENT_UPDATED,
                updated.id(),
                Map.of(
                        "id", updated.id(),
                        "appSlug", updated.appSlug(),
                        "bundleVersion", updated.bundleVersion(),
                        "status", updated.status(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteWebApp(PlatformAuthPrincipal principal, String id) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);
        checkCircuitBreaker(tenantId);

        String cleanId = validateId(id);
        boolean deleted = safeDbCall(tenantId, () -> repository.deleteById(tenantId, cleanId));
        if (!deleted) {
            throw new ApiErrorException(
                    404, "NOT_FOUND", "Standalone web app not found: " + cleanId);
        }

        recordUsageSafe(
                tenantId,
                cleanId,
                "DELETE",
                principal.principalId(),
                null,
                204,
                EVENT_DELETED,
                correlationId);
        publishCloudEvent(tenantId, EVENT_DELETED, cleanId, Map.of("id", cleanId, "deleted", true));
    }

    public UsageSummaryResponse getUsageSummary(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);
        checkCircuitBreaker(tenantId);

        int safeLimit = limit == null ? 50 : Math.min(Math.max(limit, 1), 200);
        UsageSummaryResponse summary =
                safeDbCall(tenantId, () -> repository.summarizeUsage(tenantId, safeLimit));
        recordUsageSafe(
                tenantId,
                null,
                "USAGE_SUMMARY",
                principal.principalId(),
                null,
                200,
                EVENT_USAGE_VIEWED,
                correlationId);
        return summary;
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = requireTenant(principal);
        String correlationId = resolveCorrelationId(principal);
        checkRateLimit(tenantId);

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable remove = () -> list.remove(emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(err -> remove.run());

        CloudEventEnvelope connected =
                new CloudEventEnvelope(
                        "1.0",
                        UUID.randomUUID().toString(),
                        EVENT_SOURCE,
                        EVENT_STREAM_OPENED,
                        clock.instant().toString(),
                        "application/json",
                        tenantId,
                        Map.of("tenantId", tenantId, "correlationId", correlationId));
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(connected.id())
                            .name(connected.type())
                            .data(objectMapper.writeValueAsString(connected)));
        } catch (IOException | JacksonException ex) {
            list.remove(emitter);
        }
        return emitter;
    }

    public void recordDownstreamFailure(String tenantId) {
        CircuitBreakerState state =
                circuitBreakers.computeIfAbsent(tenantId, k -> new CircuitBreakerState());
        state.recordFailure(clock.instant(), failureThreshold, failureWindow, circuitOpenDuration);
    }

    public void recordDownstreamSuccess(String tenantId) {
        CircuitBreakerState state = circuitBreakers.get(tenantId);
        if (state != null) {
            state.recordSuccess();
        }
    }

    public CloudEventEnvelope buildCloudEvent(
            String type, String subject, Map<String, Object> data) {
        return new CloudEventEnvelope(
                "1.0",
                UUID.randomUUID().toString(),
                EVENT_SOURCE,
                type,
                clock.instant().toString(),
                "application/json",
                subject,
                data);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest =
                    md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private void publishCloudEvent(
            String tenantId, String type, String subject, Map<String, Object> data) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope = buildCloudEvent(type, subject, data);
        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(envelope);
        } catch (JacksonException ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(envelope.id())
                                .name(envelope.type())
                                .data(serialized));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private <T> T safeDbCall(String tenantId, DbOperation<T> op) {
        try {
            T result = op.run();
            recordDownstreamSuccess(tenantId);
            return result;
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordDownstreamFailure(tenantId);
            throw new ApiErrorException(
                    503,
                    "BACKEND_UNAVAILABLE",
                    "Standalone web app storage temporarily unavailable",
                    true);
        }
    }

    private void recordUsageSafe(
            String tenantId,
            String webAppId,
            String operation,
            String actorId,
            String idempotencyKey,
            int httpStatus,
            String eventType,
            String correlationId) {
        UsageEntry entry =
                new UsageEntry(
                        "use_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        webAppId,
                        operation,
                        actorId,
                        idempotencyKey,
                        httpStatus,
                        eventType,
                        correlationId,
                        clock.instant());
        repository.recordUsage(entry);
    }

    private void checkRateLimit(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new TokenBucket(bucketCapacity, refillPerSecond, clock.instant()));
        if (!bucket.tryConsume(clock.instant())) {
            throw new ApiErrorException(
                    429, "RATE_LIMITED", "Too many requests for tenant " + tenantId, true);
        }
    }

    private void checkCircuitBreaker(String tenantId) {
        CircuitBreakerState state = circuitBreakers.get(tenantId);
        if (state != null && state.isOpen(clock.instant())) {
            throw new ApiErrorException(
                    503,
                    "CIRCUIT_BREAKER_OPEN",
                    "Circuit breaker is open for tenant " + tenantId,
                    true);
        }
    }

    private String computePayloadDigest(
            String appSlug,
            String customOrigin,
            String bundleVersion,
            String themeMode,
            String cspPolicySha256,
            List<String> enabledModules,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("appSlug", appSlug);
        canonical.put("customOrigin", customOrigin);
        canonical.put("bundleVersion", bundleVersion);
        canonical.put("themeMode", themeMode);
        canonical.put("cspPolicySha256", cspPolicySha256);
        canonical.put("enabledModules", enabledModules);
        canonical.put("status", status);
        try {
            return sha256Hex(objectMapper.writeValueAsString(canonical));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize canonical payload", ex);
        }
    }

    private static String validateAppSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiErrorException(400, "INVALID_APP_SLUG", "appSlug must not be blank");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!APP_SLUG_PATTERN.matcher(normalized).matches()) {
            throw new ApiErrorException(
                    422, "INVALID_APP_SLUG", "appSlug must match ^[a-z0-9][a-z0-9-]{1,126}$");
        }
        return normalized;
    }

    private static String validateHttpsOrigin(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiErrorException(400, "INVALID_ORIGIN", "customOrigin must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 2048) {
            throw new ApiErrorException(
                    422, "INVALID_ORIGIN", "customOrigin must be at most 2048 characters");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("javascript:")) {
            throw new ApiErrorException(
                    422, "INSECURE_ORIGIN", "customOrigin must use https:// scheme only");
        }
        try {
            URI uri = new URI(trimmed);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                throw new ApiErrorException(
                        422, "INSECURE_ORIGIN", "customOrigin must use https:// scheme only");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ApiErrorException(
                        422, "INVALID_ORIGIN", "customOrigin must include a valid host");
            }
            if (uri.getUserInfo() != null) {
                throw new ApiErrorException(
                        422, "INVALID_ORIGIN", "customOrigin must not include userinfo");
            }
            return trimmed;
        } catch (URISyntaxException ex) {
            throw new ApiErrorException(422, "INVALID_ORIGIN", "customOrigin is not a valid URI");
        }
    }

    private static String validateSemVer(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiErrorException(
                    400, "INVALID_BUNDLE_VERSION", "bundleVersion must not be blank");
        }
        String trimmed = raw.trim();
        if (!SEMVER_PATTERN.matcher(trimmed).matches()) {
            throw new ApiErrorException(
                    422,
                    "INVALID_BUNDLE_VERSION",
                    "bundleVersion must match strict SemVer ^\\d+\\.\\d+\\.\\d+$");
        }
        return trimmed;
    }

    private static String validateThemeMode(String raw, String defaultValue) {
        if (raw == null || raw.isBlank()) {
            if (defaultValue != null) {
                return defaultValue;
            }
            throw new ApiErrorException(400, "INVALID_THEME_MODE", "themeMode must not be blank");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_THEME_MODES.contains(normalized)) {
            throw new ApiErrorException(
                    422, "INVALID_THEME_MODE", "themeMode must be one of LIGHT, DARK, SYSTEM");
        }
        return normalized;
    }

    private static String validateStatus(String raw, String defaultValue) {
        if (raw == null || raw.isBlank()) {
            if (defaultValue != null) {
                return defaultValue;
            }
            throw new ApiErrorException(400, "INVALID_STATUS", "status must not be blank");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(normalized)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be one of ACTIVE, MAINTENANCE, ARCHIVED");
        }
        return normalized;
    }

    private static String validateCspPolicy(String raw) {
        if (raw == null || raw.isBlank()) {
            return "default-src 'self'";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 4096) {
            throw new ApiErrorException(
                    422, "INVALID_CSP_POLICY", "cspPolicy must be at most 4096 characters");
        }
        return trimmed;
    }

    private static List<String> normalizeModules(List<String> modules) {
        if (modules == null || modules.isEmpty()) {
            return List.of("merge", "split", "compress");
        }
        return modules.stream()
                .filter(m -> m != null && !m.isBlank())
                .map(m -> m.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .sorted()
                .toList();
    }

    private static String validateId(String id) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new ApiErrorException(400, "INVALID_ID", "id must be non-blank and <= 64 chars");
        }
        return id.trim();
    }

    private static String requireTenant(PlatformAuthPrincipal principal) {
        if (principal == null || principal.tenantId() == null || principal.tenantId().isBlank()) {
            throw new ApiErrorException(401, "UNAUTHENTICATED", "Authenticated tenant is required");
        }
        return principal.tenantId().trim();
    }

    private static String resolveCorrelationId(PlatformAuthPrincipal principal) {
        if (principal != null
                && principal.correlationId() != null
                && !principal.correlationId().isBlank()) {
            return principal.correlationId().trim();
        }
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    private interface DbOperation<T> {
        T run();
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private Instant lastRefill;

        private TokenBucket(double capacity, double refillPerSecond, Instant now) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefill = now;
        }

        private synchronized boolean tryConsume(Instant now) {
            double elapsedSeconds =
                    Math.max(0.0, Duration.between(lastRefill, now).toNanos() / 1_000_000_000.0);
            if (elapsedSeconds > 0.0) {
                tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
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

        private synchronized boolean isOpen(Instant now) {
            if (openUntil == null) {
                return false;
            }
            if (now.isBefore(openUntil)) {
                return true;
            }
            openUntil = null;
            failures.clear();
            return false;
        }

        private synchronized void recordFailure(
                Instant now, int threshold, Duration window, Duration openDuration) {
            Instant cutoff = now.minus(window);
            while (!failures.isEmpty() && failures.peekFirst().isBefore(cutoff)) {
                failures.pollFirst();
            }
            failures.addLast(now);
            if (failures.size() >= threshold) {
                openUntil = now.plus(openDuration);
            }
        }

        private synchronized void recordSuccess() {
            failures.clear();
            openUntil = null;
        }
    }
}
