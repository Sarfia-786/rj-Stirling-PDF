package stirling.software.SPDF.r76tauristudio;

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
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.ApiErrorException;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.CloudEventEnvelope;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.CreateTauriStudioRequest;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.CreateTauriStudioResult;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.TauriStudioRecord;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.UpdateTauriStudioRequest;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.UsageEntry;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F76 (Tauri Desktop Studio (Batch + Hotkey)). */
@Service
public class R76TauriStudioService {

    private static final Set<String> VALID_OS = Set.of("LINUX", "MACOS", "WINDOWS");
    private static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "ACTIVE", "PAUSED", "ARCHIVED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R76TauriStudioRepository repository;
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
    public R76TauriStudioService(
            R76TauriStudioRepository repository,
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

    public R76TauriStudioService(
            R76TauriStudioRepository repository,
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
                    "Tauri studio HMAC secret must be at least 32 characters");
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
        return "ephemeral-r76tds-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateTauriStudioResult createProfile(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateTauriStudioRequest req) {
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

        String name = requireNonBlank(req.profileName(), "profileName", 200);
        String os = validateOs(req.osTarget());
        String hotkey = requireNonBlank(req.globalHotkey(), "globalHotkey", 64);
        int maxBatch = validateBatch(req.maxBatchFiles());
        boolean offlineOnly = req.offlineOnly() == null || req.offlineOnly();
        String status =
                req.status() == null || req.status().isBlank()
                        ? "DRAFT"
                        : validateStatus(req.status());

        String payloadSha =
                sha256Hex(canonicalize(name, os, hotkey, maxBatch, offlineOnly, status));

        Optional<TauriStudioRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            TauriStudioRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateTauriStudioResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "tds_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String hmac = hmacSha256Hex(tenantId + ":" + id + ":" + os + ":" + payloadSha);

        TauriStudioRecord record =
                new TauriStudioRecord(
                        id,
                        tenantId,
                        idemKey,
                        name,
                        os,
                        hotkey,
                        maxBatch,
                        offlineOnly,
                        hmac,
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
                            maxBatch,
                            201,
                            R76TauriStudioModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateTauriStudioResult(record, false, event);
    }

    public List<TauriStudioRecord> listProfiles(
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

    public TauriStudioRecord getProfile(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "Tauri studio profile not found: " + id));
    }

    public TauriStudioRecord updateProfile(
            PlatformAuthPrincipal principal, String id, UpdateTauriStudioRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        TauriStudioRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Tauri studio profile not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String name =
                req.profileName() != null
                        ? requireNonBlank(req.profileName(), "profileName", 200)
                        : current.profileName();
        String hotkey =
                req.globalHotkey() != null
                        ? requireNonBlank(req.globalHotkey(), "globalHotkey", 64)
                        : current.globalHotkey();
        int maxBatch =
                req.maxBatchFiles() != null
                        ? validateBatch(req.maxBatchFiles())
                        : current.maxBatchFiles();
        boolean offlineOnly = req.offlineOnly() != null ? req.offlineOnly() : current.offlineOnly();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                name, current.osTarget(), hotkey, maxBatch, offlineOnly, status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + current.osTarget() + ":" + payloadSha);

        TauriStudioRecord updated =
                new TauriStudioRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        name,
                        current.osTarget(),
                        hotkey,
                        maxBatch,
                        offlineOnly,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        TauriStudioRecord saved =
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
                        maxBatch,
                        200,
                        R76TauriStudioModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteProfile(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "Tauri studio profile not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R76TauriStudioModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R76TauriStudioModels.CLOUDEVENT_SOURCE,
                        R76TauriStudioModels.CLOUDEVENT_TYPE,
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
                            "Tauri studio circuit breaker open for tenant",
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

    private static String validateOs(String os) {
        if (os == null || !VALID_OS.contains(os.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422, "INVALID_OS_TARGET", "osTarget must be LINUX, MACOS, or WINDOWS");
        }
        return os.trim().toUpperCase();
    }

    private static int validateBatch(Integer count) {
        if (count == null || count < 1 || count > 1000) {
            throw new ApiErrorException(
                    422, "INVALID_MAX_BATCH_FILES", "maxBatchFiles must be between 1 and 1000");
        }
        return count;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be DRAFT, ACTIVE, PAUSED, or ARCHIVED");
        }
        return norm;
    }

    private String canonicalize(
            String name, String os, String hotkey, int maxBatch, boolean offline, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("profileName", name);
        m.put("osTarget", os);
        m.put("globalHotkey", hotkey);
        m.put("maxBatchFiles", maxBatch);
        m.put("offlineOnly", offline);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, TauriStudioRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("osTarget", rec.osTarget());
        data.put("status", rec.status());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R76TauriStudioModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R76TauriStudioModels.CLOUDEVENT_SOURCE,
                R76TauriStudioModels.CLOUDEVENT_TYPE,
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
