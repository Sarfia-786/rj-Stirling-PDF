package stirling.software.SPDF.r61webhooks;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.ApiErrorException;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.CloudEventEnvelope;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.CreateWebhookRequest;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.CreateWebhookResult;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.UpdateWebhookRequest;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.UsageEntry;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.UsageSummaryResponse;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.WebhookPipelineRecord;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F61 (R03 CloudEvents & Webhook Pipeline). */
@Service
public class R61WebhooksService {

    private static final Set<String> VALID_FILTERS =
            Set.of("ALL", "JOB_COMPLETED", "JOB_FAILED", "POLICY_CHANGED");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "PAUSED", "DISABLED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R61WebhooksRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacKeyBytes;
    private final int rateLimitCapacity;
    private final Duration rateLimitWindow;

    private final Map<String, Deque<Instant>> failureWindows = new ConcurrentHashMap<>();
    private final Map<String, TokenBucket> rateBuckets = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> sseEmitters =
            new ConcurrentHashMap<>();

    @Autowired
    public R61WebhooksService(
            R61WebhooksRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.auth.token-secret:}") String configuredSecret) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                resolveSecret(configuredSecret),
                60,
                Duration.ofMinutes(1));
    }

    public R61WebhooksService(
            R61WebhooksRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            String hmacSecret,
            int rateLimitCapacity,
            Duration rateLimitWindow) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacSecret == null || hmacSecret.length() < 32) {
            throw new IllegalArgumentException(
                    "Webhook pipeline HMAC secret must be at least 32 characters");
        }
        this.hmacKeyBytes = hmacSecret.getBytes(StandardCharsets.UTF_8);
        this.rateLimitCapacity = Math.max(1, rateLimitCapacity);
        this.rateLimitWindow = Objects.requireNonNull(rateLimitWindow, "rateLimitWindow required");
    }

    private static String resolveSecret(String configuredSecret) {
        if (configuredSecret != null && configuredSecret.length() >= 32) {
            return configuredSecret;
        }
        String env = System.getenv("STIRLING_PLATFORM_TOKEN_SECRET");
        if (env != null && env.length() >= 32) {
            return env;
        }
        return "ephemeral-r61wh-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateWebhookResult createSubscription(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateWebhookRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }

        String idemKey =
                headerIdemKey != null && !headerIdemKey.isBlank()
                        ? headerIdemKey.trim()
                        : (req.idempotencyKey() == null ? "" : req.idempotencyKey().trim());
        if (idemKey.isBlank() || idemKey.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key is required (1..128 chars)");
        }

        String name = requireNonBlank(req.subscriptionName(), "subscriptionName", 200);
        String url = validateHttpsUrl(req.targetUrl());
        String filter = validateFilter(req.eventFilter());
        int retries = validateRetries(req.maxRetries());
        int timeoutMs = validateTimeout(req.timeoutMs());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String payloadSha = sha256Hex(canonicalize(name, url, filter, retries, timeoutMs, status));

        Optional<WebhookPipelineRecord> existing =
                repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            WebhookPipelineRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateWebhookResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "whk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String signingHmac = hmacSha256Hex(tenantId + ":" + id + ":" + url + ":" + payloadSha);

        WebhookPipelineRecord record =
                new WebhookPipelineRecord(
                        id,
                        tenantId,
                        idemKey,
                        name,
                        url,
                        filter,
                        retries,
                        timeoutMs,
                        signingHmac,
                        status,
                        payloadSha,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        try {
            repository.insert(record);
            repository.recordUsage(
                    new UsageEntry(
                            "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                            tenantId,
                            id,
                            "CREATE",
                            principal.principalId(),
                            idemKey,
                            retries,
                            201,
                            R61WebhooksModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateWebhookResult(record, false, event);
    }

    public List<WebhookPipelineRecord> listSubscriptions(
            PlatformAuthPrincipal principal, String status, Integer limit, Integer offset) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        int safeLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        if (status != null && !status.isBlank()) {
            validateStatus(status);
        }
        return repository.listByTenant(tenantId, status, safeLimit, safeOffset);
    }

    public WebhookPipelineRecord getSubscription(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "Webhook pipeline not found: " + id));
    }

    public WebhookPipelineRecord updateSubscription(
            PlatformAuthPrincipal principal, String id, UpdateWebhookRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        WebhookPipelineRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Webhook pipeline not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String name =
                req.subscriptionName() != null
                        ? requireNonBlank(req.subscriptionName(), "subscriptionName", 200)
                        : current.subscriptionName();
        String url =
                req.targetUrl() != null ? validateHttpsUrl(req.targetUrl()) : current.targetUrl();
        String filter =
                req.eventFilter() != null
                        ? validateFilter(req.eventFilter())
                        : current.eventFilter();
        int retries =
                req.maxRetries() != null ? validateRetries(req.maxRetries()) : current.maxRetries();
        int timeoutMs =
                req.timeoutMs() != null ? validateTimeout(req.timeoutMs()) : current.timeoutMs();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha = sha256Hex(canonicalize(name, url, filter, retries, timeoutMs, status));
        Instant now = clock.instant();
        String newHmac = hmacSha256Hex(tenantId + ":" + id + ":" + url + ":" + payloadSha);

        WebhookPipelineRecord updated =
                new WebhookPipelineRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        name,
                        url,
                        filter,
                        retries,
                        timeoutMs,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        WebhookPipelineRecord saved =
                repository
                        .updateWithOptimisticLock(updated, req.expectedVersion())
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                409,
                                                "OPTIMISTIC_LOCK_CONFLICT",
                                                "Concurrent update detected"));

        repository.recordUsage(
                new UsageEntry(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        tenantId,
                        id,
                        "UPDATE",
                        principal.principalId(),
                        null,
                        retries,
                        200,
                        R61WebhooksModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteSubscription(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "Webhook pipeline not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R61WebhooksModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R61WebhooksModels.CLOUDEVENT_SOURCE,
                        R61WebhooksModels.CLOUDEVENT_TYPE,
                        id,
                        clock.instant().toString(),
                        "application/json",
                        tenantId,
                        Map.of("action", "DELETED", "id", id)));
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository.summarizeUsage(
                tenantId, limit == null ? 25 : Math.max(1, Math.min(limit, 100)));
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(60_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(e -> list.remove(emitter));
        return emitter;
    }

    public void recordCircuitFailure(String tenantId) {
        Deque<Instant> window = failureWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        Instant now = clock.instant();
        synchronized (window) {
            pruneWindow(window, now);
            window.addLast(now);
        }
    }

    private void checkCircuitAndRateLimit(String tenantId) {
        Deque<Instant> window = failureWindows.get(tenantId);
        Instant now = clock.instant();
        if (window != null) {
            synchronized (window) {
                pruneWindow(window, now);
                if (window.size() >= CIRCUIT_FAILURE_THRESHOLD) {
                    throw new ApiErrorException(
                            503,
                            "CIRCUIT_BREAKER_OPEN",
                            "Webhook pipeline circuit breaker open for tenant",
                            true);
                }
            }
        }
        TokenBucket bucket =
                rateBuckets.computeIfAbsent(
                        tenantId, k -> new TokenBucket(rateLimitCapacity, rateLimitWindow, now));
        if (!bucket.tryConsume(now)) {
            throw new ApiErrorException(
                    429, "RATE_LIMIT_EXCEEDED", "Adaptive token-bucket rate limit exceeded", true);
        }
    }

    private static void pruneWindow(Deque<Instant> window, Instant now) {
        Instant cutoff = now.minus(CIRCUIT_WINDOW);
        while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
            window.pollFirst();
        }
    }

    private static String requireNonBlank(String val, String field, int maxLen) {
        if (val == null || val.isBlank() || val.trim().length() > maxLen) {
            throw new ApiErrorException(
                    400,
                    "INVALID_" + field.toUpperCase(),
                    field + " is required (1.." + maxLen + ")");
        }
        return val.trim();
    }

    private static String validateHttpsUrl(String url) {
        if (url == null
                || !url.trim().startsWith("https://")
                || url.trim().length() < 12
                || url.trim().length() > 512) {
            throw new ApiErrorException(
                    422, "INVALID_TARGET_URL", "targetUrl must be a valid https:// URL");
        }
        return url.trim();
    }

    private static String validateFilter(String filter) {
        if (filter == null || !VALID_FILTERS.contains(filter.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_EVENT_FILTER",
                    "eventFilter must be ALL, JOB_COMPLETED, JOB_FAILED, or POLICY_CHANGED");
        }
        return filter.trim().toUpperCase();
    }

    private static int validateRetries(Integer retries) {
        if (retries == null || retries < 0 || retries > 10) {
            throw new ApiErrorException(
                    422, "INVALID_MAX_RETRIES", "maxRetries must be between 0 and 10");
        }
        return retries;
    }

    private static int validateTimeout(Integer timeoutMs) {
        if (timeoutMs == null || timeoutMs < 500 || timeoutMs > 30000) {
            throw new ApiErrorException(
                    422, "INVALID_TIMEOUT_MS", "timeoutMs must be between 500 and 30000");
        }
        return timeoutMs;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be ACTIVE, PAUSED, or DISABLED");
        }
        return norm;
    }

    private String canonicalize(
            String name, String url, String filter, int retries, int timeoutMs, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("subscriptionName", name);
        m.put("targetUrl", url);
        m.put("eventFilter", filter);
        m.put("maxRetries", retries);
        m.put("timeoutMs", timeoutMs);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, WebhookPipelineRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("eventFilter", rec.eventFilter());
        data.put("status", rec.status());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R61WebhooksModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R61WebhooksModels.CLOUDEVENT_SOURCE,
                R61WebhooksModels.CLOUDEVENT_TYPE,
                id,
                clock.instant().toString(),
                "application/json",
                tenantId,
                data);
    }

    private void broadcastEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = sseEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("cloudevent").data(event));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static final class TokenBucket {
        private final int capacity;
        private final Duration window;
        private double tokens;
        private Instant lastRefill;

        private TokenBucket(int capacity, Duration window, Instant now) {
            this.capacity = capacity;
            this.window = window;
            this.tokens = capacity;
            this.lastRefill = now;
        }

        synchronized boolean tryConsume(Instant now) {
            long elapsedMs = Math.max(0L, Duration.between(lastRefill, now).toMillis());
            if (elapsedMs > 0 && window.toMillis() > 0) {
                double refill = (elapsedMs / (double) window.toMillis()) * capacity;
                tokens = Math.min(capacity, tokens + refill);
                lastRefill = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
