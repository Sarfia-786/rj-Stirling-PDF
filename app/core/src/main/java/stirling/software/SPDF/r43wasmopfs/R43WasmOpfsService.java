package stirling.software.SPDF.r43wasmopfs;

import java.io.IOException;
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
import java.util.LinkedHashSet;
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
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.ApiErrorException;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.CloudEventEnvelope;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.CreateWasmOpfsPolicyRequest;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.CreateWasmOpfsPolicyResult;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UpdateWasmOpfsPolicyRequest;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UsageEntry;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UsageSummaryResponse;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.WasmOpfsPolicyRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for R43-F43 (Browser WASM+OPFS Zero-Upload Mode) with SHA-256 payload digesting,
 * HMAC-SHA256 policy signing, constant-time verification, per-tenant circuit breaker, adaptive
 * token-bucket rate limiter, idempotency, optimistic locking, immutable usage ledger, and
 * CloudEvents 1.0 + SSE fan-out.
 */
@Service
public class R43WasmOpfsService {

    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> VALID_ISOLATION_MODES =
            Set.of("COOP_COEP_STRICT", "SANDBOX_WORKER", "EPHEMERAL_RAM");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "PAUSED", "REVOKED");
    private static final int MIN_QUOTA_MB = 32;
    private static final int MAX_QUOTA_MB = 4096;
    private static final int MAX_ALLOWED_OPS = 64;
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);
    private static final int DEFAULT_PAGE_LIMIT = 50;
    private static final int MAX_PAGE_LIMIT = 200;

    private final R43WasmOpfsRepository repository;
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
    public R43WasmOpfsService(
            R43WasmOpfsRepository repository,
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

    public R43WasmOpfsService(
            R43WasmOpfsRepository repository,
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
                    "WASM+OPFS policy HMAC secret must be at least 32 characters");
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
        return "ephemeral-r43wasm-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateWasmOpfsPolicyResult createPolicy(
            PlatformAuthPrincipal principal,
            String headerIdemKey,
            CreateWasmOpfsPolicyRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                validateIdempotencyKey(
                        headerIdemKey != null && !headerIdemKey.isBlank()
                                ? headerIdemKey
                                : req.idempotencyKey());
        String policyName = validatePolicyName(req.policyName());
        String wasmModuleSha256 = validateSha256Hex(req.wasmModuleSha256());
        int opfsQuotaMb = validateQuotaMb(req.opfsQuotaMb());
        String isolationMode = validateIsolationMode(req.isolationMode());
        boolean zeroUploadEnforced = req.zeroUploadEnforced() == null || req.zeroUploadEnforced();
        List<String> allowedOps = validateAllowedOps(req.allowedOps());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String payloadSha256 =
                computePayloadDigest(
                        policyName,
                        wasmModuleSha256,
                        opfsQuotaMb,
                        isolationMode,
                        zeroUploadEnforced,
                        allowedOps,
                        status);

        try {
            Optional<WasmOpfsPolicyRecord> existing =
                    repository.findByIdempotencyKey(tenantId, idempotencyKey);
            if (existing.isPresent()) {
                WasmOpfsPolicyRecord prev = existing.get();
                if (!constantTimeEquals(prev.payloadSha256(), payloadSha256)) {
                    throw new ApiErrorException(
                            409,
                            "IDEMPOTENCY_MISMATCH",
                            "Idempotency key already used with a different payload");
                }
                Instant now = clock.instant();
                CloudEventEnvelope event = buildCloudEvent(prev, "CREATE_REPLAY", now);
                repository.appendUsage(
                        new UsageEntry(
                                UUID.randomUUID().toString(),
                                tenantId,
                                prev.id(),
                                "CREATE_REPLAY",
                                principal.principalId(),
                                idempotencyKey,
                                prev.opfsQuotaMb(),
                                200,
                                R43WasmOpfsModels.CLOUDEVENT_TYPE,
                                principal.correlationId(),
                                now));
                return new CreateWasmOpfsPolicyResult(prev, true, event);
            }

            Instant now = clock.instant();
            String id = "wasmopfs-" + UUID.randomUUID();
            long version = 1L;
            String policyHmac =
                    computePolicyHmac(
                            tenantId,
                            id,
                            wasmModuleSha256,
                            opfsQuotaMb,
                            isolationMode,
                            zeroUploadEnforced,
                            allowedOps,
                            status,
                            version,
                            payloadSha256);

            WasmOpfsPolicyRecord record =
                    new WasmOpfsPolicyRecord(
                            id,
                            tenantId,
                            idempotencyKey,
                            policyName,
                            wasmModuleSha256,
                            opfsQuotaMb,
                            isolationMode,
                            zeroUploadEnforced,
                            allowedOps,
                            policyHmac,
                            status,
                            payloadSha256,
                            version,
                            principal.principalId(),
                            now,
                            now);

            repository.insert(record);
            CloudEventEnvelope event = buildCloudEvent(record, "CREATE", now);
            repository.appendUsage(
                    new UsageEntry(
                            UUID.randomUUID().toString(),
                            tenantId,
                            record.id(),
                            "CREATE",
                            principal.principalId(),
                            idempotencyKey,
                            record.opfsQuotaMb(),
                            201,
                            R43WasmOpfsModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
            broadcastEvent(tenantId, event);
            return new CreateWasmOpfsPolicyResult(record, false, event);
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordFailure(tenantId);
            throw ex;
        }
    }

    public List<WasmOpfsPolicyRecord> listPolicies(
            PlatformAuthPrincipal principal, String status, Integer limit, Integer offset) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        String statusFilter = status == null || status.isBlank() ? null : validateStatus(status);
        int safeLimit = clampLimit(limit);
        int safeOffset = offset == null || offset < 0 ? 0 : offset;
        try {
            return repository.listByTenant(tenantId, statusFilter, safeLimit, safeOffset);
        } catch (RuntimeException ex) {
            recordFailure(tenantId);
            throw ex;
        }
    }

    public WasmOpfsPolicyRecord getPolicy(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        String validId = validateId(id);
        try {
            return repository
                    .findById(tenantId, validId)
                    .orElseThrow(
                            () ->
                                    new ApiErrorException(
                                            404, "POLICY_NOT_FOUND", "WASM+OPFS policy not found"));
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordFailure(tenantId);
            throw ex;
        }
    }

    public WasmOpfsPolicyRecord updatePolicy(
            PlatformAuthPrincipal principal, String id, UpdateWasmOpfsPolicyRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        String validId = validateId(id);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1L) {
            throw new ApiErrorException(
                    400, "INVALID_VERSION", "expectedVersion (>= 1) is required for updates");
        }
        try {
            WasmOpfsPolicyRecord current =
                    repository
                            .findById(tenantId, validId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "POLICY_NOT_FOUND",
                                                    "WASM+OPFS policy not found"));

            if (current.version() != req.expectedVersion()) {
                throw new ApiErrorException(
                        409,
                        "VERSION_CONFLICT",
                        "Policy version mismatch: expected "
                                + req.expectedVersion()
                                + " but current is "
                                + current.version());
            }

            String policyName =
                    req.policyName() == null
                            ? current.policyName()
                            : validatePolicyName(req.policyName());
            String wasmModuleSha256 =
                    req.wasmModuleSha256() == null
                            ? current.wasmModuleSha256()
                            : validateSha256Hex(req.wasmModuleSha256());
            int opfsQuotaMb =
                    req.opfsQuotaMb() == null
                            ? current.opfsQuotaMb()
                            : validateQuotaMb(req.opfsQuotaMb());
            String isolationMode =
                    req.isolationMode() == null
                            ? current.isolationMode()
                            : validateIsolationMode(req.isolationMode());
            boolean zeroUploadEnforced =
                    req.zeroUploadEnforced() == null
                            ? current.zeroUploadEnforced()
                            : req.zeroUploadEnforced();
            List<String> allowedOps =
                    req.allowedOps() == null
                            ? current.allowedOps()
                            : validateAllowedOps(req.allowedOps());
            String status = req.status() == null ? current.status() : validateStatus(req.status());

            String payloadSha256 =
                    computePayloadDigest(
                            policyName,
                            wasmModuleSha256,
                            opfsQuotaMb,
                            isolationMode,
                            zeroUploadEnforced,
                            allowedOps,
                            status);

            long nextVersion = current.version() + 1L;
            Instant now = clock.instant();
            String policyHmac =
                    computePolicyHmac(
                            tenantId,
                            current.id(),
                            wasmModuleSha256,
                            opfsQuotaMb,
                            isolationMode,
                            zeroUploadEnforced,
                            allowedOps,
                            status,
                            nextVersion,
                            payloadSha256);

            WasmOpfsPolicyRecord updated =
                    new WasmOpfsPolicyRecord(
                            current.id(),
                            tenantId,
                            current.idempotencyKey(),
                            policyName,
                            wasmModuleSha256,
                            opfsQuotaMb,
                            isolationMode,
                            zeroUploadEnforced,
                            allowedOps,
                            policyHmac,
                            status,
                            payloadSha256,
                            nextVersion,
                            current.createdBy(),
                            current.createdAt(),
                            now);

            boolean saved = repository.updateOptimistic(updated, req.expectedVersion());
            if (!saved) {
                throw new ApiErrorException(
                        409,
                        "VERSION_CONFLICT",
                        "Concurrent update detected for policy " + current.id());
            }

            CloudEventEnvelope event = buildCloudEvent(updated, "UPDATE", now);
            repository.appendUsage(
                    new UsageEntry(
                            UUID.randomUUID().toString(),
                            tenantId,
                            updated.id(),
                            "UPDATE",
                            principal.principalId(),
                            updated.idempotencyKey(),
                            updated.opfsQuotaMb(),
                            200,
                            R43WasmOpfsModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
            broadcastEvent(tenantId, event);
            return updated;
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordFailure(tenantId);
            throw ex;
        }
    }

    public void deletePolicy(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        String validId = validateId(id);
        try {
            WasmOpfsPolicyRecord existing =
                    repository
                            .findById(tenantId, validId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "POLICY_NOT_FOUND",
                                                    "WASM+OPFS policy not found"));
            boolean deleted = repository.deleteById(tenantId, validId);
            if (!deleted) {
                throw new ApiErrorException(404, "POLICY_NOT_FOUND", "WASM+OPFS policy not found");
            }
            CloudEventEnvelope event = buildCloudEvent(existing, "DELETE", clock.instant());
            broadcastEvent(tenantId, event);
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordFailure(tenantId);
            throw ex;
        }
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        int safeLimit = clampLimit(limit);
        try {
            return repository.summarizeUsage(tenantId, safeLimit);
        } catch (RuntimeException ex) {
            recordFailure(tenantId);
            throw ex;
        }
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        return emitter;
    }

    /** Verifies both payload SHA-256 digest and HMAC-SHA256 policy signature in constant time. */
    public boolean verifyPolicyHmac(WasmOpfsPolicyRecord record) {
        if (record == null || record.policyHmac() == null || record.payloadSha256() == null) {
            return false;
        }
        String expectedPayload =
                computePayloadDigest(
                        record.policyName(),
                        record.wasmModuleSha256(),
                        record.opfsQuotaMb(),
                        record.isolationMode(),
                        record.zeroUploadEnforced(),
                        record.allowedOps(),
                        record.status());
        if (!constantTimeEquals(expectedPayload, record.payloadSha256())) {
            return false;
        }
        String expectedHmac =
                computePolicyHmac(
                        record.tenantId(),
                        record.id(),
                        record.wasmModuleSha256(),
                        record.opfsQuotaMb(),
                        record.isolationMode(),
                        record.zeroUploadEnforced(),
                        record.allowedOps(),
                        record.status(),
                        record.version(),
                        expectedPayload);
        return constantTimeEquals(expectedHmac, record.policyHmac());
    }

    /** Records an upstream/persistence failure against the per-tenant circuit breaker window. */
    public void recordFailure(String tenantId) {
        Instant now = clock.instant();
        Deque<Instant> window = failureWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (window) {
            pruneWindow(window, now);
            window.addLast(now);
        }
    }

    private void checkCircuitAndRateLimit(String tenantId) {
        Instant now = clock.instant();
        Deque<Instant> window = failureWindows.get(tenantId);
        if (window != null) {
            synchronized (window) {
                pruneWindow(window, now);
                if (window.size() >= CIRCUIT_FAILURE_THRESHOLD) {
                    throw new ApiErrorException(
                            503,
                            "CIRCUIT_OPEN",
                            "Tenant WASM+OPFS circuit breaker is open; retry after cooldown",
                            true);
                }
            }
        }
        TokenBucket bucket =
                rateBuckets.computeIfAbsent(
                        tenantId, k -> new TokenBucket(rateLimitCapacity, rateLimitWindow, now));
        if (!bucket.tryConsume(now)) {
            throw new ApiErrorException(
                    429,
                    "RATE_LIMITED",
                    "Tenant WASM+OPFS rate limit exceeded; retry shortly",
                    true);
        }
    }

    private static void pruneWindow(Deque<Instant> window, Instant now) {
        Instant cutoff = now.minus(CIRCUIT_WINDOW);
        while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
            window.removeFirst();
        }
    }

    private String computePayloadDigest(
            String policyName,
            String wasmModuleSha256,
            int opfsQuotaMb,
            String isolationMode,
            boolean zeroUploadEnforced,
            List<String> allowedOps,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("policyName", policyName);
        canonical.put("wasmModuleSha256", wasmModuleSha256);
        canonical.put("opfsQuotaMb", opfsQuotaMb);
        canonical.put("isolationMode", isolationMode);
        canonical.put("zeroUploadEnforced", zeroUploadEnforced);
        canonical.put("allowedOps", allowedOps);
        canonical.put("status", status);
        String json = objectMapper.writeValueAsString(canonical);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String computePolicyHmac(
            String tenantId,
            String id,
            String wasmModuleSha256,
            int opfsQuotaMb,
            String isolationMode,
            boolean zeroUploadEnforced,
            List<String> allowedOps,
            String status,
            long version,
            String payloadSha256) {
        String material =
                tenantId
                        + "|"
                        + id
                        + "|"
                        + wasmModuleSha256
                        + "|"
                        + opfsQuotaMb
                        + "|"
                        + isolationMode
                        + "|"
                        + zeroUploadEnforced
                        + "|"
                        + String.join(",", allowedOps)
                        + "|"
                        + status
                        + "|"
                        + version
                        + "|"
                        + payloadSha256;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(material.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 signing failed", ex);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private CloudEventEnvelope buildCloudEvent(
            WasmOpfsPolicyRecord record, String action, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("policyId", record.id());
        data.put("policyName", record.policyName());
        data.put("wasmModuleSha256", record.wasmModuleSha256());
        data.put("opfsQuotaMb", record.opfsQuotaMb());
        data.put("isolationMode", record.isolationMode());
        data.put("zeroUploadEnforced", record.zeroUploadEnforced());
        data.put("status", record.status());
        data.put("version", record.version());
        return new CloudEventEnvelope(
                R43WasmOpfsModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R43WasmOpfsModels.CLOUDEVENT_SOURCE,
                R43WasmOpfsModels.CLOUDEVENT_TYPE,
                record.id(),
                now.toString(),
                "application/json",
                record.tenantId(),
                data);
    }

    private void broadcastEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = sseEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String payload = objectMapper.writeValueAsString(event);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(event.id())
                                .name(R43WasmOpfsModels.CLOUDEVENT_TYPE)
                                .data(payload));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private static String validateId(String id) {
        if (id == null || id.isBlank() || id.length() > 64) {
            throw new ApiErrorException(400, "INVALID_ID", "Valid policy id is required");
        }
        return id.trim();
    }

    private static String validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key (1..128 chars) is required");
        }
        return key.trim();
    }

    private static String validatePolicyName(String name) {
        if (name == null || name.isBlank() || name.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_POLICY_NAME", "policyName (1..128 chars) is required");
        }
        return name.trim();
    }

    private static String validateSha256Hex(String sha256) {
        if (sha256 == null) {
            throw new ApiErrorException(
                    400,
                    "INVALID_WASM_SHA256",
                    "wasmModuleSha256 must be a 64-character hex string");
        }
        String normalized = sha256.trim().toLowerCase(Locale.ROOT);
        if (!HEX_64.matcher(normalized).matches()) {
            throw new ApiErrorException(
                    400,
                    "INVALID_WASM_SHA256",
                    "wasmModuleSha256 must be a 64-character hex string");
        }
        return normalized;
    }

    private static int validateQuotaMb(Integer quotaMb) {
        if (quotaMb == null || quotaMb < MIN_QUOTA_MB || quotaMb > MAX_QUOTA_MB) {
            throw new ApiErrorException(
                    400,
                    "INVALID_OPFS_QUOTA",
                    "opfsQuotaMb must be between " + MIN_QUOTA_MB + " and " + MAX_QUOTA_MB);
        }
        return quotaMb;
    }

    private static String validateIsolationMode(String mode) {
        if (mode == null || mode.isBlank()) {
            throw new ApiErrorException(400, "INVALID_ISOLATION_MODE", "isolationMode is required");
        }
        String normalized = mode.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ISOLATION_MODES.contains(normalized)) {
            throw new ApiErrorException(
                    400,
                    "INVALID_ISOLATION_MODE",
                    "isolationMode must be COOP_COEP_STRICT, SANDBOX_WORKER, or EPHEMERAL_RAM");
        }
        return normalized;
    }

    private static List<String> validateAllowedOps(List<String> ops) {
        if (ops == null || ops.isEmpty()) {
            throw new ApiErrorException(
                    400, "INVALID_ALLOWED_OPS", "allowedOps must contain at least one operation");
        }
        if (ops.size() > MAX_ALLOWED_OPS) {
            throw new ApiErrorException(
                    400,
                    "INVALID_ALLOWED_OPS",
                    "allowedOps must contain at most " + MAX_ALLOWED_OPS + " entries");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String op : ops) {
            if (op == null || op.isBlank() || op.length() > 64) {
                throw new ApiErrorException(
                        400,
                        "INVALID_ALLOWED_OPS",
                        "Each allowedOps entry must be 1..64 non-blank characters");
            }
            normalized.add(op.trim().toUpperCase(Locale.ROOT));
        }
        return List.copyOf(new ArrayList<>(normalized));
    }

    private static String validateStatus(String status) {
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(normalized)) {
            throw new ApiErrorException(
                    400, "INVALID_STATUS", "status must be ACTIVE, PAUSED, or REVOKED");
        }
        return normalized;
    }

    private static int clampLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_PAGE_LIMIT;
        }
        return Math.min(limit, MAX_PAGE_LIMIT);
    }

    private static final class TokenBucket {
        private final int capacity;
        private final double refillTokensPerNanos;
        private double availableTokens;
        private Instant lastRefill;

        TokenBucket(int capacity, Duration refillWindow, Instant now) {
            this.capacity = capacity;
            this.refillTokensPerNanos = (double) capacity / Math.max(1L, refillWindow.toNanos());
            this.availableTokens = capacity;
            this.lastRefill = now;
        }

        synchronized boolean tryConsume(Instant now) {
            long elapsedNanos = Math.max(0L, Duration.between(lastRefill, now).toNanos());
            if (elapsedNanos > 0L) {
                availableTokens =
                        Math.min(capacity, availableTokens + elapsedNanos * refillTokensPerNanos);
                lastRefill = now;
            }
            if (availableTokens >= 1.0) {
                availableTokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
