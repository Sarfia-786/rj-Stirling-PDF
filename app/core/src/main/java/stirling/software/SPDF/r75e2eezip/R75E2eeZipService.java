package stirling.software.SPDF.r75e2eezip;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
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

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.ApiErrorException;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.CloudEventEnvelope;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.CreateE2eeArchiveRequest;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.CreateE2eeArchiveResult;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.E2eeArchiveRecord;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UpdateE2eeArchiveRequest;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UsageEntry;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F75 (R08 E2EE Encrypted Batch Archive). */
@Service
public class R75E2eeZipService {

    private static final Set<String> VALID_CIPHERS = Set.of("AES_256_GCM", "CHACHA20_POLY1305");
    private static final Set<String> VALID_KDFS = Set.of("PBKDF2_SHA256", "HKDF_SHA256");
    private static final Set<String> VALID_STATUSES =
            Set.of("STAGING", "SEALED", "EXPIRED", "SHREDDED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;

    private final R75E2eeZipRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacKeyBytes;
    private final int rateLimitCapacity;
    private final Duration rateLimitWindow;
    private final SecureRandom secureRandom = new SecureRandom();

    private final Map<String, Deque<Instant>> failureWindows = new ConcurrentHashMap<>();
    private final Map<String, TokenBucket> rateBuckets = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> sseEmitters =
            new ConcurrentHashMap<>();

    @Autowired
    public R75E2eeZipService(
            R75E2eeZipRepository repository,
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

    public R75E2eeZipService(
            R75E2eeZipRepository repository,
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
                    "E2EE batch archive HMAC secret must be at least 32 characters");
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
        return "ephemeral-r75e2e-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    /** Real AES-256-GCM authenticated encryption (prepends 12-byte random IV). */
    public byte[] sealArchiveBytes(byte[] plaintext, byte[] rawKey32, byte[] aad) {
        if (rawKey32 == null || rawKey32.length != 32) {
            throw new ApiErrorException(400, "INVALID_AES_KEY", "AES-256-GCM requires 32-byte key");
        }
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(rawKey32, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            byte[] ct = cipher.doFinal(plaintext);
            byte[] out = new byte[GCM_IV_LEN + ct.length];
            System.arraycopy(iv, 0, out, 0, GCM_IV_LEN);
            System.arraycopy(ct, 0, out, GCM_IV_LEN, ct.length);
            return out;
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("AES-256-GCM encryption failed", ex);
        }
    }

    /** Real AES-256-GCM authenticated decryption; throws on tampered ciphertext or AAD. */
    public byte[] openArchiveBytes(byte[] sealed, byte[] rawKey32, byte[] aad) {
        if (rawKey32 == null || rawKey32.length != 32) {
            throw new ApiErrorException(400, "INVALID_AES_KEY", "AES-256-GCM requires 32-byte key");
        }
        if (sealed == null || sealed.length <= GCM_IV_LEN) {
            throw new ApiErrorException(400, "INVALID_CIPHERTEXT", "Sealed archive is truncated");
        }
        try {
            byte[] iv = Arrays.copyOfRange(sealed, 0, GCM_IV_LEN);
            byte[] ct = Arrays.copyOfRange(sealed, GCM_IV_LEN, sealed.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(rawKey32, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(ct);
        } catch (GeneralSecurityException ex) {
            throw new ApiErrorException(
                    422, "AEAD_VERIFICATION_FAILED", "Archive authentication tag failed");
        }
    }

    public CreateE2eeArchiveResult createArchive(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateE2eeArchiveRequest req) {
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

        String name = requireNonBlank(req.archiveName(), "archiveName", 200);
        String cipher = validateCipher(req.cipherSuite());
        String kdf = validateKdf(req.kdfAlgorithm());
        int items = validateItemCount(req.itemCount());
        int retention = validateRetention(req.retentionDays());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "STAGING"
                        : validateStatus(req.status());

        String payloadSha = sha256Hex(canonicalize(name, cipher, kdf, items, retention, status));

        Optional<E2eeArchiveRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            E2eeArchiveRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateE2eeArchiveResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String hmac = hmacSha256Hex(tenantId + ":" + id + ":" + cipher + ":" + payloadSha);

        E2eeArchiveRecord record =
                new E2eeArchiveRecord(
                        id,
                        tenantId,
                        idemKey,
                        name,
                        cipher,
                        kdf,
                        items,
                        retention,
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
                            items,
                            201,
                            R75E2eeZipModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateE2eeArchiveResult(record, false, event);
    }

    public List<E2eeArchiveRecord> listArchives(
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

    public E2eeArchiveRecord getArchive(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "E2EE archive not found: " + id));
    }

    public E2eeArchiveRecord updateArchive(
            PlatformAuthPrincipal principal, String id, UpdateE2eeArchiveRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        E2eeArchiveRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404, "NOT_FOUND", "E2EE archive not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String name =
                req.archiveName() != null
                        ? requireNonBlank(req.archiveName(), "archiveName", 200)
                        : current.archiveName();
        int items =
                req.itemCount() != null ? validateItemCount(req.itemCount()) : current.itemCount();
        int retention =
                req.retentionDays() != null
                        ? validateRetention(req.retentionDays())
                        : current.retentionDays();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                name,
                                current.cipherSuite(),
                                current.kdfAlgorithm(),
                                items,
                                retention,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + current.cipherSuite() + ":" + payloadSha);

        E2eeArchiveRecord updated =
                new E2eeArchiveRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        name,
                        current.cipherSuite(),
                        current.kdfAlgorithm(),
                        items,
                        retention,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        E2eeArchiveRecord saved =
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
                        items,
                        200,
                        R75E2eeZipModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteArchive(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "E2EE archive not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R75E2eeZipModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R75E2eeZipModels.CLOUDEVENT_SOURCE,
                        R75E2eeZipModels.CLOUDEVENT_TYPE,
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
                            "E2EE archive circuit breaker open for tenant",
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

    private static String validateCipher(String cipher) {
        if (cipher == null || !VALID_CIPHERS.contains(cipher.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_CIPHER_SUITE",
                    "cipherSuite must be AES_256_GCM or CHACHA20_POLY1305");
        }
        return cipher.trim().toUpperCase();
    }

    private static String validateKdf(String kdf) {
        if (kdf == null || !VALID_KDFS.contains(kdf.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_KDF_ALGORITHM",
                    "kdfAlgorithm must be PBKDF2_SHA256 or HKDF_SHA256");
        }
        return kdf.trim().toUpperCase();
    }

    private static int validateItemCount(Integer cnt) {
        if (cnt == null || cnt < 1 || cnt > 10000) {
            throw new ApiErrorException(
                    422, "INVALID_ITEM_COUNT", "itemCount must be between 1 and 10000");
        }
        return cnt;
    }

    private static int validateRetention(Integer days) {
        if (days == null || days < 1 || days > 3650) {
            throw new ApiErrorException(
                    422, "INVALID_RETENTION_DAYS", "retentionDays must be between 1 and 3650");
        }
        return days;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be STAGING, SEALED, EXPIRED, or SHREDDED");
        }
        return norm;
    }

    private String canonicalize(
            String name, String cipher, String kdf, int items, int retention, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("archiveName", name);
        m.put("cipherSuite", cipher);
        m.put("kdfAlgorithm", kdf);
        m.put("itemCount", items);
        m.put("retentionDays", retention);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, E2eeArchiveRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("cipherSuite", rec.cipherSuite());
        data.put("status", rec.status());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R75E2eeZipModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R75E2eeZipModels.CLOUDEVENT_SOURCE,
                R75E2eeZipModels.CLOUDEVENT_TYPE,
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
