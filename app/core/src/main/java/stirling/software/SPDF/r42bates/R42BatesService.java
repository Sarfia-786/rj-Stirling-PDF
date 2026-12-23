package stirling.software.SPDF.r42bates;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
import stirling.software.SPDF.r42bates.R42BatesModels.ApiErrorException;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesJobRecord;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesUsageEntry;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesUsageSummaryResponse;
import stirling.software.SPDF.r42bates.R42BatesModels.CloudEventEnvelope;
import stirling.software.SPDF.r42bates.R42BatesModels.CreateBatesJobRequest;
import stirling.software.SPDF.r42bates.R42BatesModels.CreateBatesJobResult;
import stirling.software.SPDF.r42bates.R42BatesModels.UpdateBatesJobRequest;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F42 (Legal Bates Stamping & Slip-Sheets).
 *
 * <p>Provides strict validation, deterministic Bates end-label calculation, SHA-256 idempotency
 * digests, HMAC-SHA256 custody signing, constant-time verification, per-tenant circuit breaking,
 * adaptive token-bucket rate limiting, optimistic locking, immutable usage ledger auditing,
 * CloudEvents 1.0 envelopes, and SSE broadcasting.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R42BatesService {

    public static final Pattern BATES_PREFIX_PATTERN = Pattern.compile("^[A-Z0-9_-]{2,24}$");
    public static final int MIN_PAGE_COUNT = 1;
    public static final int MAX_PAGE_COUNT = 50_000;
    public static final int MIN_ZERO_PAD_WIDTH = 4;
    public static final int MAX_ZERO_PAD_WIDTH = 12;

    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_MILLIS = 30_000L;
    private static final int DEFAULT_RATE_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SECOND = 15.0;
    private static final int DEFAULT_LIST_LIMIT = 50;
    private static final int MAX_LIST_LIMIT = 200;

    private final R42BatesRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKeyBytes;
    private final int rateCapacity;
    private final double rateRefillPerSecond;

    private final ConcurrentHashMap<String, CircuitState> circuits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> rateBuckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R42BatesService(
            R42BatesRepository repository,
            ObjectMapper objectMapper,
            @Value("${r42.bates.hmac.secret:${stirling.documents.hmac-secret}}")
                    String configuredSecret) {
        this(
                repository,
                objectMapper,
                resolveHmacKey(configuredSecret),
                DEFAULT_RATE_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R42BatesService(
            R42BatesRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKeyBytes,
            int rateCapacity,
            double rateRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKeyBytes == null || hmacKeyBytes.length < 16) {
            throw new IllegalArgumentException("hmacKeyBytes must be at least 16 bytes");
        }
        this.hmacKeyBytes = hmacKeyBytes.clone();
        this.rateCapacity = Math.max(1, rateCapacity);
        this.rateRefillPerSecond = Math.max(0.0, rateRefillPerSecond);
    }

    public CreateBatesJobResult createJob(
            PlatformAuthPrincipal principal,
            String idempotencyKeyHeader,
            CreateBatesJobRequest request) {
        String tenantId = requireTenant(principal);
        enforceRateLimit(tenantId);
        enforceCircuitClosed(tenantId);

        if (request == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                resolveIdempotencyKey(idempotencyKeyHeader, request.idempotencyKey());
        String matterCode = requireTrimmed(request.matterCode(), "matterCode", 128);
        String batesPrefix = validateBatesPrefix(request.batesPrefix());
        long startNumber = validateStartNumber(request.startNumber());
        int pageCount = validatePageCount(request.pageCount());
        int zeroPadWidth = validateZeroPadWidth(request.zeroPadWidth());
        String stampPosition =
                request.stampPosition() == null || request.stampPosition().isBlank()
                        ? "BOTTOM_RIGHT"
                        : validateStampPosition(request.stampPosition());
        boolean includeSlipSheets = Boolean.TRUE.equals(request.includeSlipSheets());
        String status =
                request.status() == null || request.status().isBlank()
                        ? "QUEUED"
                        : validateStatus(request.status());

        String endBatesLabel =
                computeEndBatesLabel(batesPrefix, startNumber, pageCount, zeroPadWidth);
        String payloadSha256 =
                computePayloadSha256(
                        matterCode,
                        batesPrefix,
                        startNumber,
                        pageCount,
                        zeroPadWidth,
                        endBatesLabel,
                        stampPosition,
                        includeSlipSheets,
                        status);

        try {
            Optional<BatesJobRecord> existingOpt =
                    repository.findByIdempotencyKey(tenantId, idempotencyKey);
            if (existingOpt.isPresent()) {
                BatesJobRecord existing = existingOpt.get();
                boolean hashMatches = constantTimeEquals(existing.payloadSha256(), payloadSha256);
                if (!hashMatches) {
                    throw new ApiErrorException(
                            409,
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency key already used with a different payload");
                }
                CloudEventEnvelope replayEvent =
                        buildEvent(tenantId, existing, "REPLAY", principal.principalId());
                appendUsage(
                        tenantId,
                        existing.id(),
                        "REPLAY",
                        principal,
                        idempotencyKey,
                        existing.pageCount(),
                        200,
                        replayEvent.type());
                recordCircuitSuccess(tenantId);
                return new CreateBatesJobResult(existing, true, replayEvent);
            }

            Instant now = Instant.now();
            String jobId = "bates_" + UUID.randomUUID().toString().replace("-", "");
            String custodyHmac =
                    computeCustodyHmac(
                            tenantId,
                            jobId,
                            matterCode,
                            batesPrefix,
                            startNumber,
                            pageCount,
                            zeroPadWidth,
                            endBatesLabel,
                            stampPosition,
                            includeSlipSheets,
                            status,
                            payloadSha256);

            BatesJobRecord record =
                    new BatesJobRecord(
                            jobId,
                            tenantId,
                            idempotencyKey,
                            matterCode,
                            batesPrefix,
                            startNumber,
                            pageCount,
                            zeroPadWidth,
                            endBatesLabel,
                            stampPosition,
                            includeSlipSheets,
                            custodyHmac,
                            status,
                            payloadSha256,
                            1L,
                            principal.principalId(),
                            now,
                            now);

            BatesJobRecord saved = repository.insert(record);
            CloudEventEnvelope event =
                    buildEvent(tenantId, saved, "CREATE", principal.principalId());
            appendUsage(
                    tenantId,
                    saved.id(),
                    "CREATE",
                    principal,
                    idempotencyKey,
                    saved.pageCount(),
                    201,
                    event.type());
            broadcastEvent(tenantId, event);
            recordCircuitSuccess(tenantId);
            return new CreateBatesJobResult(saved, false, event);
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }
    }

    public List<BatesJobRecord> listJobs(
            PlatformAuthPrincipal principal, String statusFilter, Integer limit, Integer offset) {
        String tenantId = requireTenant(principal);
        enforceRateLimit(tenantId);
        enforceCircuitClosed(tenantId);

        String normalizedStatus = null;
        if (statusFilter != null && !statusFilter.isBlank()) {
            normalizedStatus = validateStatus(statusFilter);
        }
        int safeLimit =
                limit == null ? DEFAULT_LIST_LIMIT : Math.max(1, Math.min(limit, MAX_LIST_LIMIT));
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        try {
            List<BatesJobRecord> jobs =
                    repository.listByTenant(tenantId, normalizedStatus, safeLimit, safeOffset);
            recordCircuitSuccess(tenantId);
            return jobs;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }
    }

    public BatesJobRecord getJob(PlatformAuthPrincipal principal, String id) {
        String tenantId = requireTenant(principal);
        enforceRateLimit(tenantId);
        enforceCircuitClosed(tenantId);

        String cleanId = requireTrimmed(id, "id", 64);
        try {
            BatesJobRecord record =
                    repository
                            .findById(tenantId, cleanId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "NOT_FOUND",
                                                    "Bates stamping job not found"));
            recordCircuitSuccess(tenantId);
            return record;
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }
    }

    public BatesJobRecord updateJob(
            PlatformAuthPrincipal principal, String id, UpdateBatesJobRequest request) {
        String tenantId = requireTenant(principal);
        enforceRateLimit(tenantId);
        enforceCircuitClosed(tenantId);

        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "INVALID_VERSION", "expectedVersion must be a positive integer");
        }

        String cleanId = requireTrimmed(id, "id", 64);
        try {
            BatesJobRecord current =
                    repository
                            .findById(tenantId, cleanId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "NOT_FOUND",
                                                    "Bates stamping job not found"));

            if (current.version() != request.expectedVersion()) {
                throw new ApiErrorException(
                        409,
                        "VERSION_CONFLICT",
                        "Optimistic locking conflict: expected version "
                                + request.expectedVersion()
                                + " but current version is "
                                + current.version());
            }

            String matterCode =
                    request.matterCode() == null
                            ? current.matterCode()
                            : requireTrimmed(request.matterCode(), "matterCode", 128);
            String batesPrefix =
                    request.batesPrefix() == null
                            ? current.batesPrefix()
                            : validateBatesPrefix(request.batesPrefix());
            long startNumber =
                    request.startNumber() == null
                            ? current.startNumber()
                            : validateStartNumber(request.startNumber());
            int pageCount =
                    request.pageCount() == null
                            ? current.pageCount()
                            : validatePageCount(request.pageCount());
            int zeroPadWidth =
                    request.zeroPadWidth() == null
                            ? current.zeroPadWidth()
                            : validateZeroPadWidth(request.zeroPadWidth());
            String stampPosition =
                    request.stampPosition() == null
                            ? current.stampPosition()
                            : validateStampPosition(request.stampPosition());
            boolean includeSlipSheets =
                    request.includeSlipSheets() == null
                            ? current.includeSlipSheets()
                            : request.includeSlipSheets();
            String status =
                    request.status() == null ? current.status() : validateStatus(request.status());

            String endBatesLabel =
                    computeEndBatesLabel(batesPrefix, startNumber, pageCount, zeroPadWidth);
            String payloadSha256 =
                    computePayloadSha256(
                            matterCode,
                            batesPrefix,
                            startNumber,
                            pageCount,
                            zeroPadWidth,
                            endBatesLabel,
                            stampPosition,
                            includeSlipSheets,
                            status);
            String custodyHmac =
                    computeCustodyHmac(
                            tenantId,
                            current.id(),
                            matterCode,
                            batesPrefix,
                            startNumber,
                            pageCount,
                            zeroPadWidth,
                            endBatesLabel,
                            stampPosition,
                            includeSlipSheets,
                            status,
                            payloadSha256);

            BatesJobRecord updated =
                    new BatesJobRecord(
                            current.id(),
                            tenantId,
                            current.idempotencyKey(),
                            matterCode,
                            batesPrefix,
                            startNumber,
                            pageCount,
                            zeroPadWidth,
                            endBatesLabel,
                            stampPosition,
                            includeSlipSheets,
                            custodyHmac,
                            status,
                            payloadSha256,
                            current.version() + 1L,
                            current.createdBy(),
                            current.createdAt(),
                            Instant.now());

            boolean applied = repository.updateOptimistic(updated, request.expectedVersion());
            if (!applied) {
                throw new ApiErrorException(
                        409,
                        "VERSION_CONFLICT",
                        "Optimistic locking conflict during concurrent update");
            }

            CloudEventEnvelope event =
                    buildEvent(tenantId, updated, "UPDATE", principal.principalId());
            appendUsage(
                    tenantId,
                    updated.id(),
                    "UPDATE",
                    principal,
                    updated.idempotencyKey(),
                    updated.pageCount(),
                    200,
                    event.type());
            broadcastEvent(tenantId, event);
            recordCircuitSuccess(tenantId);
            return updated;
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }
    }

    public void deleteJob(PlatformAuthPrincipal principal, String id) {
        String tenantId = requireTenant(principal);
        enforceRateLimit(tenantId);
        enforceCircuitClosed(tenantId);

        String cleanId = requireTrimmed(id, "id", 64);
        try {
            BatesJobRecord existing =
                    repository
                            .findById(tenantId, cleanId)
                            .orElseThrow(
                                    () ->
                                            new ApiErrorException(
                                                    404,
                                                    "NOT_FOUND",
                                                    "Bates stamping job not found"));
            boolean deleted = repository.deleteById(tenantId, cleanId);
            if (!deleted) {
                throw new ApiErrorException(404, "NOT_FOUND", "Bates stamping job not found");
            }
            CloudEventEnvelope event =
                    buildEvent(tenantId, existing, "DELETE", principal.principalId());
            broadcastEvent(tenantId, event);
            recordCircuitSuccess(tenantId);
        } catch (ApiErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }
    }

    public BatesUsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = requireTenant(principal);
        enforceRateLimit(tenantId);
        enforceCircuitClosed(tenantId);

        int safeLimit =
                limit == null ? DEFAULT_LIST_LIMIT : Math.max(1, Math.min(limit, MAX_LIST_LIMIT));
        try {
            BatesUsageSummaryResponse summary = repository.getUsageSummary(tenantId, safeLimit);
            recordCircuitSuccess(tenantId);
            return summary;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }
    }

    public boolean verifyCustodyHmac(BatesJobRecord record, String providedHmac) {
        if (record == null || providedHmac == null || providedHmac.isBlank()) {
            return false;
        }
        String expected =
                computeCustodyHmac(
                        record.tenantId(),
                        record.id(),
                        record.matterCode(),
                        record.batesPrefix(),
                        record.startNumber(),
                        record.pageCount(),
                        record.zeroPadWidth(),
                        record.endBatesLabel(),
                        record.stampPosition(),
                        record.includeSlipSheets(),
                        record.status(),
                        record.payloadSha256());
        return constantTimeEquals(expected, providedHmac.trim());
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = requireTenant(principal);
        SseEmitter emitter = new SseEmitter(60_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        return emitter;
    }

    public String computeEndBatesLabel(
            String batesPrefix, long startNumber, int pageCount, int zeroPadWidth) {
        long endNumber;
        try {
            endNumber = Math.addExact(startNumber, pageCount - 1L);
        } catch (ArithmeticException ex) {
            throw new ApiErrorException(
                    400, "INVALID_RANGE", "Bates numbering range overflows 64-bit integer");
        }
        String fmt = "%s-%0" + zeroPadWidth + "d";
        return String.format(Locale.ROOT, fmt, batesPrefix, endNumber);
    }

    public String computePayloadSha256(
            String matterCode,
            String batesPrefix,
            long startNumber,
            int pageCount,
            int zeroPadWidth,
            String endBatesLabel,
            String stampPosition,
            boolean includeSlipSheets,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("batesPrefix", batesPrefix);
        canonical.put("endBatesLabel", endBatesLabel);
        canonical.put("includeSlipSheets", includeSlipSheets);
        canonical.put("matterCode", matterCode);
        canonical.put("pageCount", pageCount);
        canonical.put("stampPosition", stampPosition);
        canonical.put("startNumber", startNumber);
        canonical.put("status", status);
        canonical.put("zeroPadWidth", zeroPadWidth);
        String json = objectMapper.writeValueAsString(canonical);
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    public String computeCustodyHmac(
            String tenantId,
            String jobId,
            String matterCode,
            String batesPrefix,
            long startNumber,
            int pageCount,
            int zeroPadWidth,
            String endBatesLabel,
            String stampPosition,
            boolean includeSlipSheets,
            String status,
            String payloadSha256) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        jobId,
                        matterCode,
                        batesPrefix,
                        Long.toString(startNumber),
                        Integer.toString(pageCount),
                        Integer.toString(zeroPadWidth),
                        endBatesLabel,
                        stampPosition,
                        Boolean.toString(includeSlipSheets),
                        status,
                        payloadSha256);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 algorithm unavailable", ex);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private void appendUsage(
            String tenantId,
            String batesJobId,
            String operation,
            PlatformAuthPrincipal principal,
            String idempotencyKey,
            int pageCount,
            int httpStatus,
            String eventType) {
        String correlationId =
                principal.correlationId() == null || principal.correlationId().isBlank()
                        ? UUID.randomUUID().toString()
                        : principal.correlationId();
        BatesUsageEntry entry =
                new BatesUsageEntry(
                        "bu_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        batesJobId,
                        operation,
                        principal.principalId(),
                        idempotencyKey,
                        pageCount,
                        httpStatus,
                        eventType,
                        correlationId,
                        Instant.now());
        repository.appendUsage(entry);
    }

    private CloudEventEnvelope buildEvent(
            String tenantId, BatesJobRecord record, String action, String actorId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("jobId", record.id());
        data.put("matterCode", record.matterCode());
        data.put("batesPrefix", record.batesPrefix());
        data.put("startNumber", record.startNumber());
        data.put("pageCount", record.pageCount());
        data.put("endBatesLabel", record.endBatesLabel());
        data.put("status", record.status());
        data.put("version", record.version());
        data.put("actorId", actorId);
        return new CloudEventEnvelope(
                R42BatesModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R42BatesModels.CLOUDEVENT_SOURCE,
                R42BatesModels.CLOUDEVENT_TYPE,
                record.id(),
                Instant.now().toString(),
                "application/json",
                tenantId,
                data);
    }

    private void broadcastEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String payload = objectMapper.writeValueAsString(event);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().id(event.id()).name(event.type()).data(payload));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private void enforceCircuitClosed(String tenantId) {
        CircuitState state = circuits.computeIfAbsent(tenantId, k -> new CircuitState());
        long now = System.currentTimeMillis();
        synchronized (state) {
            if (state.openUntilMillis > now) {
                throw new ApiErrorException(
                        503,
                        "CIRCUIT_OPEN",
                        "Tenant Bates stamping circuit breaker is open; retry later",
                        true);
            }
            if (state.openUntilMillis != 0L && now >= state.openUntilMillis) {
                state.consecutiveFailures = 0;
                state.openUntilMillis = 0L;
            }
        }
    }

    private void recordCircuitSuccess(String tenantId) {
        CircuitState state = circuits.get(tenantId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.consecutiveFailures = 0;
            state.openUntilMillis = 0L;
        }
    }

    private void recordCircuitFailure(String tenantId) {
        CircuitState state = circuits.computeIfAbsent(tenantId, k -> new CircuitState());
        synchronized (state) {
            state.consecutiveFailures++;
            if (state.consecutiveFailures >= CIRCUIT_FAILURE_THRESHOLD) {
                state.openUntilMillis = System.currentTimeMillis() + CIRCUIT_OPEN_MILLIS;
            }
        }
    }

    private void enforceRateLimit(String tenantId) {
        TokenBucket bucket =
                rateBuckets.computeIfAbsent(
                        tenantId, k -> new TokenBucket(rateCapacity, rateRefillPerSecond));
        if (!bucket.tryAcquire()) {
            throw new ApiErrorException(
                    429, "RATE_LIMITED", "Too many requests for tenant; retry after backoff", true);
        }
    }

    private static String requireTenant(PlatformAuthPrincipal principal) {
        if (principal == null || principal.tenantId() == null || principal.tenantId().isBlank()) {
            throw new ApiErrorException(401, "UNAUTHENTICATED", "Authenticated tenant is required");
        }
        return principal.tenantId().trim();
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String key = (headerKey != null && !headerKey.isBlank()) ? headerKey : bodyKey;
        return requireTrimmed(key, "idempotencyKey", 128);
    }

    private static String requireTrimmed(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(
                    400, "INVALID_" + field.toUpperCase(Locale.ROOT), field + " is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ApiErrorException(
                    400,
                    "INVALID_" + field.toUpperCase(Locale.ROOT),
                    field + " exceeds maximum length of " + maxLength);
        }
        return trimmed;
    }

    private static String validateBatesPrefix(String prefix) {
        if (prefix == null || !BATES_PREFIX_PATTERN.matcher(prefix.trim()).matches()) {
            throw new ApiErrorException(
                    400, "INVALID_BATES_PREFIX", "batesPrefix must match ^[A-Z0-9_-]{2,24}$");
        }
        return prefix.trim();
    }

    private static long validateStartNumber(Long startNumber) {
        if (startNumber == null || startNumber < 1L) {
            throw new ApiErrorException(400, "INVALID_START_NUMBER", "startNumber must be >= 1");
        }
        return startNumber;
    }

    private static int validatePageCount(Integer pageCount) {
        if (pageCount == null || pageCount < MIN_PAGE_COUNT || pageCount > MAX_PAGE_COUNT) {
            throw new ApiErrorException(
                    400,
                    "INVALID_PAGE_COUNT",
                    "pageCount must be between " + MIN_PAGE_COUNT + " and " + MAX_PAGE_COUNT);
        }
        return pageCount;
    }

    private static int validateZeroPadWidth(Integer zeroPadWidth) {
        if (zeroPadWidth == null
                || zeroPadWidth < MIN_ZERO_PAD_WIDTH
                || zeroPadWidth > MAX_ZERO_PAD_WIDTH) {
            throw new ApiErrorException(
                    400,
                    "INVALID_ZERO_PAD_WIDTH",
                    "zeroPadWidth must be between "
                            + MIN_ZERO_PAD_WIDTH
                            + " and "
                            + MAX_ZERO_PAD_WIDTH);
        }
        return zeroPadWidth;
    }

    private static String validateStampPosition(String position) {
        String normalized = position.trim().toUpperCase(Locale.ROOT);
        if (!R42BatesModels.VALID_STAMP_POSITIONS.contains(normalized)) {
            throw new ApiErrorException(
                    400,
                    "INVALID_STAMP_POSITION",
                    "stampPosition must be one of TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT");
        }
        return normalized;
    }

    private static String validateStatus(String status) {
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!R42BatesModels.VALID_STATUSES.contains(normalized)) {
            throw new ApiErrorException(
                    400,
                    "INVALID_STATUS",
                    "status must be one of QUEUED, STAMPED, VERIFIED, REVOKED");
        }
        return normalized;
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                return sha256.digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }

    private static final class CircuitState {
        int consecutiveFailures;
        long openUntilMillis;
    }

    private static final class TokenBucket {
        private final int capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(int capacity, double refillPerSecond) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryAcquire() {
            long now = System.nanoTime();
            double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
            if (elapsedSeconds > 0.0 && refillPerSecond > 0.0) {
                tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
                lastRefillNanos = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
