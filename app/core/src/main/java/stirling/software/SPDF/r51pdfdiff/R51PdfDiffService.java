package stirling.software.SPDF.r51pdfdiff;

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
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.ApiErrorException;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.CloudEventEnvelope;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.CreatePdfDiffRequest;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.CreatePdfDiffResult;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.PdfDiffRecord;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UpdatePdfDiffRequest;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UsageEntry;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F51 (Pixel + Structural PDF Diff Comparator). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R51PdfDiffService {

    private static final Set<String> VALID_MODES =
            Set.of("PIXEL_ONLY", "STRUCTURAL_DOM", "HYBRID_PIXEL_STRUCTURAL");
    private static final Set<String> VALID_STATUSES =
            Set.of("QUEUED", "DIFFED", "CLEAN", "CHANGED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R51PdfDiffRepository repository;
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
    public R51PdfDiffService(
            R51PdfDiffRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.auth.token-secret:${stirling.documents.hmac-secret}}")
                    String configuredSecret) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                resolveSecret(configuredSecret),
                60,
                Duration.ofMinutes(1));
    }

    public R51PdfDiffService(
            R51PdfDiffRepository repository,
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
                    "PDF diff HMAC secret must be at least 32 characters");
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
        return "ephemeral-r51diff-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreatePdfDiffResult createDiffJob(
            PlatformAuthPrincipal principal, String headerIdemKey, CreatePdfDiffRequest req) {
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

        String baseSha = validateSha256(req.baselineDocSha256(), "baselineDocSha256");
        String candSha = validateSha256(req.candidateDocSha256(), "candidateDocSha256");
        String mode = validateMode(req.diffMode());
        int dpi = validateDpi(req.renderDpi());
        int tol = validateTolerance(req.tolerancePct());
        String status =
                req.status() == null || req.status().isBlank()
                        ? (constantTimeEquals(baseSha, candSha) ? "CLEAN" : "DIFFED")
                        : validateStatus(req.status());

        String payloadSha = sha256Hex(canonicalize(baseSha, candSha, mode, dpi, tol, status));

        Optional<PdfDiffRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            PdfDiffRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreatePdfDiffResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "dif_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String reportHmac =
                hmacSha256Hex(
                        tenantId + ":" + id + ":" + baseSha + ":" + candSha + ":" + payloadSha);

        PdfDiffRecord record =
                new PdfDiffRecord(
                        id,
                        tenantId,
                        idemKey,
                        baseSha,
                        candSha,
                        mode,
                        dpi,
                        tol,
                        reportHmac,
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
                            R51PdfDiffModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreatePdfDiffResult(record, false, event);
    }

    public List<PdfDiffRecord> listDiffJobs(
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

    public PdfDiffRecord getDiffJob(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "PDF diff job not found: " + id));
    }

    public PdfDiffRecord updateDiffJob(
            PlatformAuthPrincipal principal, String id, UpdatePdfDiffRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        PdfDiffRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404, "NOT_FOUND", "PDF diff job not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String mode = req.diffMode() != null ? validateMode(req.diffMode()) : current.diffMode();
        int dpi = req.renderDpi() != null ? validateDpi(req.renderDpi()) : current.renderDpi();
        int tol =
                req.tolerancePct() != null
                        ? validateTolerance(req.tolerancePct())
                        : current.tolerancePct();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                current.baselineDocSha256(),
                                current.candidateDocSha256(),
                                mode,
                                dpi,
                                tol,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(
                        tenantId
                                + ":"
                                + id
                                + ":"
                                + current.baselineDocSha256()
                                + ":"
                                + current.candidateDocSha256()
                                + ":"
                                + payloadSha);

        PdfDiffRecord updated =
                new PdfDiffRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        current.baselineDocSha256(),
                        current.candidateDocSha256(),
                        mode,
                        dpi,
                        tol,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        PdfDiffRecord saved =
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
                        R51PdfDiffModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteDiffJob(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "PDF diff job not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R51PdfDiffModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R51PdfDiffModels.CLOUDEVENT_SOURCE,
                        R51PdfDiffModels.CLOUDEVENT_TYPE,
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
                            "PDF diff circuit breaker open for tenant",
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

    private static String validateSha256(String sha, String field) {
        if (sha == null || !sha.trim().matches("^[0-9a-fA-F]{64}$")) {
            throw new ApiErrorException(
                    422,
                    "INVALID_" + field.toUpperCase(),
                    field + " must be a 64-character hex SHA-256 digest");
        }
        return sha.trim().toLowerCase();
    }

    private static String validateMode(String mode) {
        if (mode == null || !VALID_MODES.contains(mode.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_DIFF_MODE",
                    "diffMode must be PIXEL_ONLY, STRUCTURAL_DOM, or HYBRID_PIXEL_STRUCTURAL");
        }
        return mode.trim().toUpperCase();
    }

    private static int validateDpi(Integer dpi) {
        if (dpi == null || dpi < 72 || dpi > 600) {
            throw new ApiErrorException(
                    422, "INVALID_RENDER_DPI", "renderDpi must be between 72 and 600");
        }
        return dpi;
    }

    private static int validateTolerance(Integer tol) {
        if (tol == null || tol < 0 || tol > 25) {
            throw new ApiErrorException(
                    422, "INVALID_TOLERANCE_PCT", "tolerancePct must be between 0 and 25");
        }
        return tol;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be QUEUED, DIFFED, CLEAN, or CHANGED");
        }
        return norm;
    }

    private String canonicalize(
            String baseSha, String candSha, String mode, int dpi, int tol, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("baselineDocSha256", baseSha);
        m.put("candidateDocSha256", candSha);
        m.put("diffMode", mode);
        m.put("renderDpi", dpi);
        m.put("tolerancePct", tol);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, PdfDiffRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("diffMode", rec.diffMode());
        data.put("renderDpi", rec.renderDpi());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R51PdfDiffModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R51PdfDiffModels.CLOUDEVENT_SOURCE,
                R51PdfDiffModels.CLOUDEVENT_TYPE,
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
