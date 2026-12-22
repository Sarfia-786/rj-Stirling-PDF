package stirling.software.SPDF.r41redact;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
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
import stirling.software.SPDF.r41redact.R41RedactModels.ApiErrorException;
import stirling.software.SPDF.r41redact.R41RedactModels.CloudEventEnvelope;
import stirling.software.SPDF.r41redact.R41RedactModels.CreateRedactionRequest;
import stirling.software.SPDF.r41redact.R41RedactModels.CreateRedactionResult;
import stirling.software.SPDF.r41redact.R41RedactModels.RedactionRegion;
import stirling.software.SPDF.r41redact.R41RedactModels.StreamRasterRedactionRecord;
import stirling.software.SPDF.r41redact.R41RedactModels.UpdateRedactionRequest;
import stirling.software.SPDF.r41redact.R41RedactModels.UsageEntry;
import stirling.software.SPDF.r41redact.R41RedactModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F41 (Irreversible Stream+Raster Redact). */
@Service
public class R41RedactService {

    private static final Set<String> VALID_MODES =
            Set.of("STREAM_AND_RASTER", "RASTER_ONLY", "GLYPH_PURGE");
    private static final Set<String> VALID_STATUSES =
            Set.of("QUEUED", "REDACTED", "VERIFIED", "REVOKED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R41RedactRepository repository;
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
    public R41RedactService(
            R41RedactRepository repository,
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

    public R41RedactService(
            R41RedactRepository repository,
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
                    "Redaction attestation HMAC secret must be at least 32 characters");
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
        return "ephemeral-r41red-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateRedactionResult createRedaction(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateRedactionRequest req) {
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

        String documentName = requireNonBlank(req.documentName(), "documentName", 200);
        String sourceSha = validateSha256(req.sourceDocSha256());
        String mode = validateMode(req.redactionMode());
        int dpi = validateDpi(req.rasterDpi());
        List<RedactionRegion> regions = validateRegions(req.regions());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "REDACTED"
                        : validateStatus(req.status());

        String payloadSha =
                sha256Hex(canonicalize(documentName, sourceSha, mode, dpi, regions, status));

        Optional<StreamRasterRedactionRecord> existing =
                repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            StreamRasterRedactionRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateRedactionResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String attestationHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        StreamRasterRedactionRecord record =
                new StreamRasterRedactionRecord(
                        id,
                        tenantId,
                        idemKey,
                        documentName,
                        sourceSha,
                        mode,
                        dpi,
                        regions,
                        attestationHmac,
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
                            dpi,
                            201,
                            R41RedactModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateRedactionResult(record, false, event);
    }

    public List<StreamRasterRedactionRecord> listRedactions(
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

    public StreamRasterRedactionRecord getRedaction(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404,
                                        "NOT_FOUND",
                                        "Stream+raster redaction job not found: " + id));
    }

    public StreamRasterRedactionRecord updateRedaction(
            PlatformAuthPrincipal principal, String id, UpdateRedactionRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        StreamRasterRedactionRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Stream+raster redaction job not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String documentName =
                req.documentName() != null
                        ? requireNonBlank(req.documentName(), "documentName", 200)
                        : current.documentName();
        String mode =
                req.redactionMode() != null
                        ? validateMode(req.redactionMode())
                        : current.redactionMode();
        int dpi = req.rasterDpi() != null ? validateDpi(req.rasterDpi()) : current.rasterDpi();
        List<RedactionRegion> regions =
                req.regions() != null ? validateRegions(req.regions()) : current.regions();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                documentName,
                                current.sourceDocSha256(),
                                mode,
                                dpi,
                                regions,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        StreamRasterRedactionRecord updated =
                new StreamRasterRedactionRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        documentName,
                        current.sourceDocSha256(),
                        mode,
                        dpi,
                        regions,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        StreamRasterRedactionRecord saved =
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
                        dpi,
                        200,
                        R41RedactModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteRedaction(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(
                    404, "NOT_FOUND", "Stream+raster redaction job not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R41RedactModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R41RedactModels.CLOUDEVENT_SOURCE,
                        R41RedactModels.CLOUDEVENT_TYPE,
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
                            "Stream+raster redaction circuit breaker open for tenant",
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

    private static String validateSha256(String sha) {
        if (sha == null || !sha.trim().matches("^[0-9a-fA-F]{64}$")) {
            throw new ApiErrorException(
                    422, "INVALID_SOURCE_SHA256", "sourceDocSha256 must be a 64-char hex SHA-256");
        }
        return sha.trim().toLowerCase();
    }

    private static String validateMode(String mode) {
        if (mode == null || !VALID_MODES.contains(mode.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_REDACTION_MODE",
                    "redactionMode must be STREAM_AND_RASTER, RASTER_ONLY, or GLYPH_PURGE");
        }
        return mode.trim().toUpperCase();
    }

    private static int validateDpi(Integer dpi) {
        if (dpi == null || dpi < 150 || dpi > 600) {
            throw new ApiErrorException(
                    422, "INVALID_RASTER_DPI", "rasterDpi must be between 150 and 600");
        }
        return dpi;
    }

    private static List<RedactionRegion> validateRegions(List<RedactionRegion> regions) {
        if (regions == null || regions.isEmpty()) {
            throw new ApiErrorException(
                    422, "INVALID_REGIONS", "At least one redaction region is required");
        }
        List<RedactionRegion> out = new ArrayList<>();
        for (RedactionRegion r : regions) {
            if (r == null
                    || r.page() < 1
                    || r.x() < 0.0
                    || r.y() < 0.0
                    || r.width() <= 0.0
                    || r.height() <= 0.0
                    || r.x() + r.width() > 1.0001
                    || r.y() + r.height() > 1.0001) {
                throw new ApiErrorException(
                        422,
                        "INVALID_REGION_BOUNDS",
                        "Redaction region coordinates must be normalized within [0, 1] and page >= 1");
            }
            out.add(r);
        }
        return List.copyOf(out);
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be QUEUED, REDACTED, VERIFIED, or REVOKED");
        }
        return norm;
    }

    private String canonicalize(
            String documentName,
            String sourceSha,
            String mode,
            int dpi,
            List<RedactionRegion> regions,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("documentName", documentName);
        m.put("sourceDocSha256", sourceSha);
        m.put("redactionMode", mode);
        m.put("rasterDpi", dpi);
        m.put("regions", regions);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, StreamRasterRedactionRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("redactionMode", rec.redactionMode());
        data.put("rasterDpi", rec.rasterDpi());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R41RedactModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R41RedactModels.CLOUDEVENT_SOURCE,
                R41RedactModels.CLOUDEVENT_TYPE,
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
