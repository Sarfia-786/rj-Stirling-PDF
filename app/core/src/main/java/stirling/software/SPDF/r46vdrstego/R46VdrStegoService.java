package stirling.software.SPDF.r46vdrstego;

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
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.ApiErrorException;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.CloudEventEnvelope;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.CreateVdrWatermarkRequest;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.CreateVdrWatermarkResult;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.UpdateVdrWatermarkRequest;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.UsageEntry;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.UsageSummaryResponse;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.VdrWatermarkRecord;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F46 (R35 Dynamic VDR Watermark & Stego). */
@Service
public class R46VdrStegoService {

    private static final Set<String> VALID_STEGO =
            Set.of("LSB_IMAGE", "GLYPH_MICROSHIFT", "HYBRID_FORENSIC");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "REVOKED", "EXPIRED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R46VdrStegoRepository repository;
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
    public R46VdrStegoService(
            R46VdrStegoRepository repository,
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

    public R46VdrStegoService(
            R46VdrStegoRepository repository,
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
                    "VDR watermark forensic HMAC secret must be at least 32 characters");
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
        return "ephemeral-r46vdr-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateVdrWatermarkResult createWatermark(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateVdrWatermarkRequest req) {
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

        String dealRoomId = requireNonBlank(req.dealRoomId(), "dealRoomId", 128);
        String viewerEmail = validateEmail(req.viewerEmail());
        String template = requireNonBlank(req.watermarkTemplate(), "watermarkTemplate", 256);
        int opacity = validateOpacity(req.opacityPct());
        String stego = validateStego(req.stegoMode());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String payloadSha =
                sha256Hex(canonicalize(dealRoomId, viewerEmail, template, opacity, stego, status));

        Optional<VdrWatermarkRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            VdrWatermarkRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateVdrWatermarkResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "vdr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String forensicHmac =
                hmacSha256Hex(
                        tenantId
                                + ":"
                                + id
                                + ":"
                                + dealRoomId
                                + ":"
                                + viewerEmail
                                + ":"
                                + payloadSha);

        VdrWatermarkRecord record =
                new VdrWatermarkRecord(
                        id,
                        tenantId,
                        idemKey,
                        dealRoomId,
                        viewerEmail,
                        template,
                        opacity,
                        stego,
                        forensicHmac,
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
                            opacity,
                            201,
                            R46VdrStegoModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateVdrWatermarkResult(record, false, event);
    }

    public List<VdrWatermarkRecord> listWatermarks(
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

    public VdrWatermarkRecord getWatermark(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "VDR watermark policy not found: " + id));
    }

    public VdrWatermarkRecord updateWatermark(
            PlatformAuthPrincipal principal, String id, UpdateVdrWatermarkRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        VdrWatermarkRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "VDR watermark policy not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String template =
                req.watermarkTemplate() != null
                        ? requireNonBlank(req.watermarkTemplate(), "watermarkTemplate", 256)
                        : current.watermarkTemplate();
        int opacity =
                req.opacityPct() != null ? validateOpacity(req.opacityPct()) : current.opacityPct();
        String stego =
                req.stegoMode() != null ? validateStego(req.stegoMode()) : current.stegoMode();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                current.dealRoomId(),
                                current.viewerEmail(),
                                template,
                                opacity,
                                stego,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(
                        tenantId
                                + ":"
                                + id
                                + ":"
                                + current.dealRoomId()
                                + ":"
                                + current.viewerEmail()
                                + ":"
                                + payloadSha);

        VdrWatermarkRecord updated =
                new VdrWatermarkRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        current.dealRoomId(),
                        current.viewerEmail(),
                        template,
                        opacity,
                        stego,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        VdrWatermarkRecord saved =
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
                        opacity,
                        200,
                        R46VdrStegoModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteWatermark(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "VDR watermark policy not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R46VdrStegoModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R46VdrStegoModels.CLOUDEVENT_SOURCE,
                        R46VdrStegoModels.CLOUDEVENT_TYPE,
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
                            "VDR watermark circuit breaker open for tenant",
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

    private static String validateEmail(String email) {
        if (email == null || !email.trim().matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new ApiErrorException(
                    422, "INVALID_VIEWER_EMAIL", "viewerEmail must be a valid email address");
        }
        return email.trim().toLowerCase();
    }

    private static int validateOpacity(Integer opacity) {
        if (opacity == null || opacity < 5 || opacity > 100) {
            throw new ApiErrorException(
                    422, "INVALID_OPACITY_PCT", "opacityPct must be between 5 and 100");
        }
        return opacity;
    }

    private static String validateStego(String stego) {
        if (stego == null || !VALID_STEGO.contains(stego.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_STEGO_MODE",
                    "stegoMode must be LSB_IMAGE, GLYPH_MICROSHIFT, or HYBRID_FORENSIC");
        }
        return stego.trim().toUpperCase();
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be ACTIVE, REVOKED, or EXPIRED");
        }
        return norm;
    }

    private String canonicalize(
            String dealRoomId,
            String viewerEmail,
            String template,
            int opacity,
            String stego,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dealRoomId", dealRoomId);
        m.put("viewerEmail", viewerEmail);
        m.put("watermarkTemplate", template);
        m.put("opacityPct", opacity);
        m.put("stegoMode", stego);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, VdrWatermarkRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("stegoMode", rec.stegoMode());
        data.put("opacityPct", rec.opacityPct());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R46VdrStegoModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R46VdrStegoModels.CLOUDEVENT_SOURCE,
                R46VdrStegoModels.CLOUDEVENT_TYPE,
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
