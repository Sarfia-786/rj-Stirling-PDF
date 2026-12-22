package stirling.software.SPDF.r74extdock;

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
import stirling.software.SPDF.r74extdock.R74ExtDockModels.ApiErrorException;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.CloudEventEnvelope;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.CreateExtDockRequest;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.CreateExtDockResult;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.ExtDockRecord;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.UpdateExtDockRequest;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.UsageEntry;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F74 (Chrome/Edge Extension Quick-PDF Dock). */
@Service
public class R74ExtDockService {

    private static final Set<String> VALID_BROWSER_TARGETS =
            Set.of("CHROME_MV3", "EDGE_MV3", "ENTERPRISE_GPO");
    private static final Set<String> VALID_ACTIONS =
            Set.of("PRINT_TO_PDF", "MERGE_TABS", "REDACT_CLIP", "OCR_CAPTURE");
    private static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "ACTIVE", "REVOKED", "ARCHIVED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R74ExtDockRepository repository;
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
    public R74ExtDockService(
            R74ExtDockRepository repository,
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

    public R74ExtDockService(
            R74ExtDockRepository repository,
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
                    "Extension dock HMAC secret must be at least 32 characters");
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
        return "ephemeral-r74ext-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateExtDockResult createDock(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateExtDockRequest req) {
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

        String dockName = requireNonBlank(req.dockName(), "dockName", 200);
        String browserTarget = validateBrowserTarget(req.browserTarget());
        String defaultAction = validateDefaultAction(req.defaultAction());
        int maxTabBatch = validateMaxTabBatch(req.maxTabBatch());
        boolean requireDomainAllowlist =
                req.requireDomainAllowlist() == null || req.requireDomainAllowlist();
        String status =
                req.status() == null || req.status().isBlank()
                        ? "DRAFT"
                        : validateStatus(req.status());

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                dockName,
                                browserTarget,
                                defaultAction,
                                maxTabBatch,
                                requireDomainAllowlist,
                                status));

        Optional<ExtDockRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            ExtDockRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateExtDockResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "dock_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String dockHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + browserTarget + ":" + payloadSha);

        ExtDockRecord record =
                new ExtDockRecord(
                        id,
                        tenantId,
                        idemKey,
                        dockName,
                        browserTarget,
                        defaultAction,
                        maxTabBatch,
                        requireDomainAllowlist,
                        dockHmac,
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
                            maxTabBatch,
                            201,
                            R74ExtDockModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateExtDockResult(record, false, event);
    }

    public List<ExtDockRecord> listDocks(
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

    public ExtDockRecord getDock(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404,
                                        "NOT_FOUND",
                                        "Extension quick-PDF dock not found: " + id));
    }

    public ExtDockRecord updateDock(
            PlatformAuthPrincipal principal, String id, UpdateExtDockRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        ExtDockRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Extension quick-PDF dock not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String dockName =
                req.dockName() != null
                        ? requireNonBlank(req.dockName(), "dockName", 200)
                        : current.dockName();
        String browserTarget =
                req.browserTarget() != null
                        ? validateBrowserTarget(req.browserTarget())
                        : current.browserTarget();
        String defaultAction =
                req.defaultAction() != null
                        ? validateDefaultAction(req.defaultAction())
                        : current.defaultAction();
        int maxTabBatch =
                req.maxTabBatch() != null
                        ? validateMaxTabBatch(req.maxTabBatch())
                        : current.maxTabBatch();
        boolean requireDomainAllowlist =
                req.requireDomainAllowlist() != null
                        ? req.requireDomainAllowlist()
                        : current.requireDomainAllowlist();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                dockName,
                                browserTarget,
                                defaultAction,
                                maxTabBatch,
                                requireDomainAllowlist,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + browserTarget + ":" + payloadSha);

        ExtDockRecord updated =
                new ExtDockRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        dockName,
                        browserTarget,
                        defaultAction,
                        maxTabBatch,
                        requireDomainAllowlist,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        ExtDockRecord saved =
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
                        maxTabBatch,
                        200,
                        R74ExtDockModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteDock(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(
                    404, "NOT_FOUND", "Extension quick-PDF dock not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R74ExtDockModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R74ExtDockModels.CLOUDEVENT_SOURCE,
                        R74ExtDockModels.CLOUDEVENT_TYPE,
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

    public boolean verifyDockHmac(ExtDockRecord record) {
        String expected =
                hmacSha256Hex(
                        record.tenantId()
                                + ":"
                                + record.id()
                                + ":"
                                + record.browserTarget()
                                + ":"
                                + record.payloadSha256());
        return constantTimeEquals(expected, record.dockHmac());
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
                            "Extension quick-PDF dock circuit breaker open for tenant",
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

    private static String validateBrowserTarget(String target) {
        if (target == null || !VALID_BROWSER_TARGETS.contains(target.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_BROWSER_TARGET",
                    "browserTarget must be CHROME_MV3, EDGE_MV3, or ENTERPRISE_GPO");
        }
        return target.trim().toUpperCase();
    }

    private static String validateDefaultAction(String action) {
        if (action == null || !VALID_ACTIONS.contains(action.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_DEFAULT_ACTION",
                    "defaultAction must be PRINT_TO_PDF, MERGE_TABS, REDACT_CLIP, or OCR_CAPTURE");
        }
        return action.trim().toUpperCase();
    }

    private static int validateMaxTabBatch(Integer batch) {
        if (batch == null || batch < 1 || batch > 50) {
            throw new ApiErrorException(
                    422, "INVALID_MAX_TAB_BATCH", "maxTabBatch must be between 1 and 50");
        }
        return batch;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be DRAFT, ACTIVE, REVOKED, or ARCHIVED");
        }
        return norm;
    }

    private String canonicalize(
            String dockName,
            String browserTarget,
            String defaultAction,
            int maxTabBatch,
            boolean requireDomainAllowlist,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dockName", dockName);
        m.put("browserTarget", browserTarget);
        m.put("defaultAction", defaultAction);
        m.put("maxTabBatch", maxTabBatch);
        m.put("requireDomainAllowlist", requireDomainAllowlist);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, ExtDockRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("browserTarget", rec.browserTarget());
        data.put("defaultAction", rec.defaultAction());
        data.put("status", rec.status());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R74ExtDockModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R74ExtDockModels.CLOUDEVENT_SOURCE,
                R74ExtDockModels.CLOUDEVENT_TYPE,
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
