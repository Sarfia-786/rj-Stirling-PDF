package stirling.software.SPDF.r44piibridge;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeException;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeRecord;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeStatus;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CloudEventEnvelope;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CreateBridgeRequest;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CreateBridgeResult;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.DetectorProfile;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UpdateBridgeRequest;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UsageLedgerEntry;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F44 (R34 Neural PII-to-Redaction Bridge).
 *
 * <p>Enforces strict validation, SHA-256 payload digesting, HMAC-SHA256 audit authentication with
 * constant-time verification, per-tenant circuit breaking (5 failures / 30s -> 503), adaptive
 * token-bucket rate limiting (429), idempotency replay/conflict semantics, optimistic locking,
 * immutable usage ledger writes, and CloudEvents 1.0 SSE fanout.
 */
@Service
public class R44PiiBridgeService {

    public static final String EVENT_SOURCE =
            "urn:stirling:pdf:r34-neural-pii-to-redaction-bridge:f44";
    public static final String EVENT_CREATED = "stirling.pdf.pii.bridge.created.v1";
    public static final String EVENT_REPLAYED = "stirling.pdf.pii.bridge.replayed.v1";
    public static final String EVENT_UPDATED = "stirling.pdf.pii.bridge.updated.v1";
    public static final String EVENT_DELETED = "stirling.pdf.pii.bridge.deleted.v1";

    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_WINDOW_MS = 30_000L;
    private static final long CIRCUIT_OPEN_MS = 30_000L;

    private static final double DEFAULT_BUCKET_CAPACITY = 60.0;
    private static final double DEFAULT_REFILL_PER_SECOND = 10.0;

    private final R44PiiBridgeRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKeyBytes;
    private final double bucketCapacity;
    private final double refillPerSecond;

    private final ConcurrentHashMap<String, TenantCircuitBreaker> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AdaptiveTokenBucket> rateLimiters =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    @Autowired
    public R44PiiBridgeService(
            R44PiiBridgeRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r44.pii.bridge.hmac-secret:}") String configuredHmacSecret) {
        this(
                repository,
                objectMapper,
                configuredHmacSecret,
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R44PiiBridgeService(
            R44PiiBridgeRepository repository,
            ObjectMapper objectMapper,
            String configuredHmacSecret,
            double bucketCapacity,
            double refillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (configuredHmacSecret != null && !configuredHmacSecret.isBlank()) {
            this.hmacKeyBytes = configuredHmacSecret.getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] ephemeral = new byte[32];
            new SecureRandom().nextBytes(ephemeral);
            this.hmacKeyBytes = ephemeral;
        }
        this.bucketCapacity = bucketCapacity;
        this.refillPerSecond = refillPerSecond;
    }

    public CreateBridgeResult createBridge(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            String correlationId,
            CreateBridgeRequest request) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        String safeActor = requireNonBlank(actorId, "actorId");
        String safeCorrelation = normalizeCorrelationId(correlationId);

        enforceRateLimit(safeTenant);
        enforceCircuitClosed(safeTenant);

        if (request == null) {
            throw new BridgeException(400, "INVALID_REQUEST", "Request body is required", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String sourceOcrJobId = validateSourceOcrJobId(request.sourceOcrJobId());
        DetectorProfile detectorProfile = DetectorProfile.parseStrict(request.detectorProfile());
        int confidencePct = validateConfidenceThreshold(request.confidenceThresholdPct());
        List<String> entityTypes = validateEntityTypes(request.entityTypes());
        boolean autoRasterize = request.autoRasterize() == null || request.autoRasterize();

        String payloadSha256 =
                computePayloadSha256(
                        sourceOcrJobId, detectorProfile, confidencePct, entityTypes, autoRasterize);

        try {
            Optional<BridgeRecord> existingOpt =
                    repository.findByTenantAndIdempotencyKey(safeTenant, idempotencyKey);
            if (existingOpt.isPresent()) {
                BridgeRecord existing = existingOpt.get();
                if (!constantTimeEquals(existing.payloadSha256(), payloadSha256)) {
                    throw new BridgeException(
                            409,
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency key was already used with a different request payload",
                            false);
                }
                recordSuccess(safeTenant);
                appendUsageQuietly(
                        safeTenant,
                        existing.id(),
                        "CREATE_REPLAY",
                        safeActor,
                        idempotencyKey,
                        existing.confidenceThresholdPct(),
                        200,
                        EVENT_REPLAYED,
                        safeCorrelation);
                emitCloudEvent(
                        safeTenant, EVENT_REPLAYED, existing.id(), safeCorrelation, existing);
                return new CreateBridgeResult(existing, true, 200);
            }

            Instant now = Instant.now();
            String id = "r44_" + UUID.randomUUID().toString().replace("-", "");
            String auditHmac =
                    computeAuditHmac(
                            id,
                            safeTenant,
                            sourceOcrJobId,
                            detectorProfile,
                            confidencePct,
                            payloadSha256,
                            BridgeStatus.ACTIVE,
                            1);

            BridgeRecord record =
                    new BridgeRecord(
                            id,
                            safeTenant,
                            idempotencyKey,
                            sourceOcrJobId,
                            detectorProfile,
                            confidencePct,
                            entityTypes,
                            autoRasterize,
                            auditHmac,
                            BridgeStatus.ACTIVE,
                            payloadSha256,
                            1,
                            safeActor,
                            now,
                            now);

            BridgeRecord inserted = repository.insertBridge(record);
            recordSuccess(safeTenant);
            appendUsageQuietly(
                    safeTenant,
                    inserted.id(),
                    "CREATE",
                    safeActor,
                    idempotencyKey,
                    inserted.confidenceThresholdPct(),
                    201,
                    EVENT_CREATED,
                    safeCorrelation);
            emitCloudEvent(safeTenant, EVENT_CREATED, inserted.id(), safeCorrelation, inserted);
            return new CreateBridgeResult(inserted, false, 201);
        } catch (BridgeException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordFailure(safeTenant);
            }
            throw ex;
        } catch (RuntimeException ex) {
            recordFailure(safeTenant);
            throw ex;
        }
    }

    public BridgeRecord getBridge(String tenantId, String bridgeId) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        String safeId = requireNonBlank(bridgeId, "bridgeId");
        enforceRateLimit(safeTenant);
        enforceCircuitClosed(safeTenant);
        return repository
                .findByIdAndTenant(safeId, safeTenant)
                .orElseThrow(
                        () ->
                                new BridgeException(
                                        404,
                                        "BRIDGE_NOT_FOUND",
                                        "PII-to-redaction bridge not found for tenant",
                                        false));
    }

    public List<BridgeRecord> listBridges(String tenantId, int limit) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        enforceRateLimit(safeTenant);
        enforceCircuitClosed(safeTenant);
        return repository.listByTenant(safeTenant, limit);
    }

    public BridgeRecord updateBridge(
            String tenantId,
            String actorId,
            String bridgeId,
            String correlationId,
            UpdateBridgeRequest request) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        String safeActor = requireNonBlank(actorId, "actorId");
        String safeId = requireNonBlank(bridgeId, "bridgeId");
        String safeCorrelation = normalizeCorrelationId(correlationId);

        enforceRateLimit(safeTenant);
        enforceCircuitClosed(safeTenant);

        if (request == null) {
            throw new BridgeException(400, "INVALID_REQUEST", "Request body is required", false);
        }

        BridgeRecord current =
                repository
                        .findByIdAndTenant(safeId, safeTenant)
                        .orElseThrow(
                                () ->
                                        new BridgeException(
                                                404,
                                                "BRIDGE_NOT_FOUND",
                                                "PII-to-redaction bridge not found for tenant",
                                                false));

        int expectedVersion =
                request.expectedVersion() == null ? current.version() : request.expectedVersion();
        if (expectedVersion != current.version()) {
            throw new BridgeException(
                    409,
                    "VERSION_CONFLICT",
                    "Bridge version mismatch: expected "
                            + expectedVersion
                            + ", actual "
                            + current.version(),
                    false);
        }

        DetectorProfile newProfile =
                request.detectorProfile() == null
                        ? current.detectorProfile()
                        : DetectorProfile.parseStrict(request.detectorProfile());
        int newConfidence =
                request.confidenceThresholdPct() == null
                        ? current.confidenceThresholdPct()
                        : validateConfidenceThreshold(request.confidenceThresholdPct());
        List<String> newEntityTypes =
                request.entityTypes() == null
                        ? current.entityTypes()
                        : validateEntityTypes(request.entityTypes());
        boolean newAutoRasterize =
                request.autoRasterize() == null ? current.autoRasterize() : request.autoRasterize();
        BridgeStatus newStatus =
                request.status() == null
                        ? current.status()
                        : BridgeStatus.parseStrict(request.status());

        String newPayloadSha256 =
                computePayloadSha256(
                        current.sourceOcrJobId(),
                        newProfile,
                        newConfidence,
                        newEntityTypes,
                        newAutoRasterize);
        int nextVersion = current.version() + 1;
        String newAuditHmac =
                computeAuditHmac(
                        current.id(),
                        safeTenant,
                        current.sourceOcrJobId(),
                        newProfile,
                        newConfidence,
                        newPayloadSha256,
                        newStatus,
                        nextVersion);

        BridgeRecord updated =
                new BridgeRecord(
                        current.id(),
                        safeTenant,
                        current.idempotencyKey(),
                        current.sourceOcrJobId(),
                        newProfile,
                        newConfidence,
                        newEntityTypes,
                        newAutoRasterize,
                        newAuditHmac,
                        newStatus,
                        newPayloadSha256,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        Instant.now());

        boolean ok = repository.updateBridgeWithOptimisticLock(updated, expectedVersion);
        if (!ok) {
            throw new BridgeException(
                    409,
                    "VERSION_CONFLICT",
                    "Concurrent modification detected while updating bridge",
                    false);
        }

        recordSuccess(safeTenant);
        appendUsageQuietly(
                safeTenant,
                updated.id(),
                "UPDATE",
                safeActor,
                updated.idempotencyKey(),
                updated.confidenceThresholdPct(),
                200,
                EVENT_UPDATED,
                safeCorrelation);
        emitCloudEvent(safeTenant, EVENT_UPDATED, updated.id(), safeCorrelation, updated);
        return updated;
    }

    public void deleteBridge(
            String tenantId, String actorId, String bridgeId, String correlationId) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        String safeActor = requireNonBlank(actorId, "actorId");
        String safeId = requireNonBlank(bridgeId, "bridgeId");
        String safeCorrelation = normalizeCorrelationId(correlationId);

        enforceRateLimit(safeTenant);
        enforceCircuitClosed(safeTenant);

        BridgeRecord existing =
                repository
                        .findByIdAndTenant(safeId, safeTenant)
                        .orElseThrow(
                                () ->
                                        new BridgeException(
                                                404,
                                                "BRIDGE_NOT_FOUND",
                                                "PII-to-redaction bridge not found for tenant",
                                                false));

        boolean deleted = repository.deleteByIdAndTenant(safeId, safeTenant);
        if (!deleted) {
            throw new BridgeException(
                    404, "BRIDGE_NOT_FOUND", "PII-to-redaction bridge not found for tenant", false);
        }

        recordSuccess(safeTenant);
        emitCloudEvent(
                safeTenant,
                EVENT_DELETED,
                existing.id(),
                safeCorrelation,
                new DeletedNotice(existing.id(), safeTenant, safeActor));
    }

    public List<UsageLedgerEntry> listUsage(String tenantId, String bridgeId, int limit) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        String safeId = requireNonBlank(bridgeId, "bridgeId");
        enforceRateLimit(safeTenant);
        enforceCircuitClosed(safeTenant);
        // Verify tenant owns the bridge before reading usage rows.
        getBridge(safeTenant, safeId);
        return repository.listUsageByBridgeAndTenant(safeId, safeTenant, limit);
    }

    public SseEmitter subscribeEvents(String tenantId) {
        String safeTenant = requireNonBlank(tenantId, "tenantId");
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(safeTenant, ignored -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());
        return emitter;
    }

    public boolean verifyAuditHmac(BridgeRecord record) {
        String expected =
                computeAuditHmac(
                        record.id(),
                        record.tenantId(),
                        record.sourceOcrJobId(),
                        record.detectorProfile(),
                        record.confidenceThresholdPct(),
                        record.payloadSha256(),
                        record.status(),
                        record.version());
        return constantTimeEquals(expected, record.auditHmac());
    }

    public void recordFailure(String tenantId) {
        circuitBreakers
                .computeIfAbsent(tenantId, ignored -> new TenantCircuitBreaker())
                .recordFailure(System.currentTimeMillis());
    }

    public void recordSuccess(String tenantId) {
        TenantCircuitBreaker cb = circuitBreakers.get(tenantId);
        if (cb != null) {
            cb.recordSuccess();
        }
    }

    public String computePayloadSha256(
            String sourceOcrJobId,
            DetectorProfile detectorProfile,
            int confidenceThresholdPct,
            List<String> entityTypes,
            boolean autoRasterize) {
        String canonical =
                sourceOcrJobId
                        + "|"
                        + detectorProfile.name()
                        + "|"
                        + confidenceThresholdPct
                        + "|"
                        + String.join(",", entityTypes)
                        + "|"
                        + autoRasterize;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (GeneralSecurityException ex) {
            throw new BridgeException(
                    500, "HASH_ERROR", "SHA-256 unavailable: " + ex.getMessage(), false);
        }
    }

    public String computeAuditHmac(
            String id,
            String tenantId,
            String sourceOcrJobId,
            DetectorProfile detectorProfile,
            int confidenceThresholdPct,
            String payloadSha256,
            BridgeStatus status,
            int version) {
        String message =
                id
                        + "|"
                        + tenantId
                        + "|"
                        + sourceOcrJobId
                        + "|"
                        + detectorProfile.name()
                        + "|"
                        + confidenceThresholdPct
                        + "|"
                        + payloadSha256
                        + "|"
                        + status.name()
                        + "|"
                        + version;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            byte[] tag = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(tag);
        } catch (GeneralSecurityException ex) {
            throw new BridgeException(
                    500, "HMAC_ERROR", "HmacSHA256 unavailable: " + ex.getMessage(), false);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private void enforceCircuitClosed(String tenantId) {
        TenantCircuitBreaker cb = circuitBreakers.get(tenantId);
        if (cb != null && cb.isOpen(System.currentTimeMillis())) {
            throw new BridgeException(
                    503,
                    "CIRCUIT_OPEN",
                    "Tenant circuit breaker is temporarily open after repeated failures",
                    true);
        }
    }

    private void enforceRateLimit(String tenantId) {
        AdaptiveTokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        ignored -> new AdaptiveTokenBucket(bucketCapacity, refillPerSecond));
        if (!bucket.tryAcquire(System.nanoTime())) {
            throw new BridgeException(
                    429,
                    "RATE_LIMITED",
                    "Adaptive tenant rate limit exceeded; retry shortly",
                    true);
        }
    }

    private void appendUsageQuietly(
            String tenantId,
            String bridgeId,
            String operation,
            String actorId,
            String idempotencyKey,
            Integer confidenceThresholdPct,
            int httpStatus,
            String eventType,
            String correlationId) {
        UsageLedgerEntry entry =
                new UsageLedgerEntry(
                        "r44u_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        bridgeId,
                        operation,
                        actorId,
                        idempotencyKey,
                        confidenceThresholdPct,
                        httpStatus,
                        eventType,
                        correlationId,
                        Instant.now());
        repository.appendUsage(entry);
    }

    private void emitCloudEvent(
            String tenantId, String type, String subject, String correlationId, Object data) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        UUID.randomUUID().toString(),
                        EVENT_SOURCE,
                        type,
                        subject,
                        Instant.now().toString(),
                        "application/json",
                        tenantId,
                        correlationId,
                        data);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (RuntimeException ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(type).id(envelope.id()).data(json));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        if (headerKey != null && !headerKey.isBlank()) {
            return validateKeyLength(headerKey.trim(), "Idempotency-Key");
        }
        if (bodyKey != null && !bodyKey.isBlank()) {
            return validateKeyLength(bodyKey.trim(), "idempotencyKey");
        }
        throw new BridgeException(
                400,
                "MISSING_IDEMPOTENCY_KEY",
                "Idempotency-Key header or field is required",
                false);
    }

    private static String validateSourceOcrJobId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BridgeException(
                    400, "INVALID_SOURCE_OCR_JOB_ID", "sourceOcrJobId is required", false);
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 128) {
            throw new BridgeException(
                    400,
                    "INVALID_SOURCE_OCR_JOB_ID",
                    "sourceOcrJobId must not exceed 128 characters",
                    false);
        }
        return trimmed;
    }

    private static int validateConfidenceThreshold(Integer raw) {
        if (raw == null || raw < 50 || raw > 100) {
            throw new BridgeException(
                    400,
                    "INVALID_CONFIDENCE_THRESHOLD",
                    "confidenceThresholdPct must be between 50 and 100",
                    false);
        }
        return raw;
    }

    private static List<String> validateEntityTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new BridgeException(
                    400, "INVALID_ENTITY_TYPES", "entityTypes must be a non-empty list", false);
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                throw new BridgeException(
                        400,
                        "INVALID_ENTITY_TYPES",
                        "entityTypes must not contain blank entries",
                        false);
            }
            normalized.add(item.trim().toUpperCase(Locale.ROOT));
        }
        return List.copyOf(new ArrayList<>(normalized));
    }

    private static String validateKeyLength(String value, String fieldName) {
        if (value.length() > 128) {
            throw new BridgeException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(Locale.ROOT).replace('-', '_'),
                    fieldName + " must not exceed 128 characters",
                    false);
        }
        return value;
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new BridgeException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(Locale.ROOT),
                    fieldName + " is required",
                    false);
        }
        return value.trim();
    }

    private static String normalizeCorrelationId(String correlationId) {
        return (correlationId == null || correlationId.isBlank())
                ? UUID.randomUUID().toString()
                : correlationId.trim();
    }

    private record DeletedNotice(String id, String tenantId, String actorId) {}

    private static final class TenantCircuitBreaker {
        private final Deque<Long> failureTimestamps = new ArrayDeque<>();
        private long openUntilMs = 0L;

        synchronized boolean isOpen(long nowMs) {
            return nowMs < openUntilMs;
        }

        synchronized void recordFailure(long nowMs) {
            long cutoff = nowMs - CIRCUIT_WINDOW_MS;
            while (!failureTimestamps.isEmpty() && failureTimestamps.peekFirst() < cutoff) {
                failureTimestamps.pollFirst();
            }
            failureTimestamps.addLast(nowMs);
            if (failureTimestamps.size() >= CIRCUIT_FAILURE_THRESHOLD) {
                openUntilMs = nowMs + CIRCUIT_OPEN_MS;
                failureTimestamps.clear();
            }
        }

        synchronized void recordSuccess() {
            failureTimestamps.clear();
            openUntilMs = 0L;
        }
    }

    private static final class AdaptiveTokenBucket {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillNanos;

        AdaptiveTokenBucket(double capacity, double refillPerSecond) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryAcquire(long nowNanos) {
            double elapsedSeconds = Math.max(0.0, (nowNanos - lastRefillNanos) / 1_000_000_000.0);
            tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
            lastRefillNanos = nowNanos;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
