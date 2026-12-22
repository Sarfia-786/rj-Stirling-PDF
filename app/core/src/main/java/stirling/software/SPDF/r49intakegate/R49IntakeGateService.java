package stirling.software.SPDF.r49intakegate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.CloudEventEnvelope;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.CreateGateRequest;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.GateMutationResult;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.IntakeGateRecord;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.IntakeUsageRecord;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.R49GateException;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.UpdateGateRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core service for R43-F49 (R01/R34 Intake & Split-Boundary Gate).
 *
 * <p>Enforces strict domain validation, SHA-256 payload digests, HMAC-SHA256 policy verification
 * using constant-time {@link MessageDigest#isEqual}, per-tenant circuit breaking (5 failures in 30s
 * -> 503), adaptive token-bucket rate limiting (429), idempotency replay/conflict semantics,
 * optimistic locking, immutable usage ledger auditing, and CloudEvents 1.0 SSE fan-out.
 */
@Service
public class R49IntakeGateService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private static final int DEFAULT_CB_FAILURE_THRESHOLD = 5;
    private static final Duration DEFAULT_CB_WINDOW = Duration.ofSeconds(30);
    private static final int DEFAULT_RATE_BUCKET_CAPACITY = 60;
    private static final double DEFAULT_RATE_REFILL_PER_SECOND = 10.0;

    private final R49IntakeGateRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final Clock clock;
    private final int rateBucketCapacity;
    private final double rateRefillPerSecond;

    private final ConcurrentHashMap<String, CircuitState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    @Autowired
    public R49IntakeGateService(
            R49IntakeGateRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r49.intake.hmac-secret:}") String configuredSecret) {
        this(
                repository,
                objectMapper,
                resolveHmacKey(configuredSecret),
                Clock.systemUTC(),
                DEFAULT_RATE_BUCKET_CAPACITY,
                DEFAULT_RATE_REFILL_PER_SECOND);
    }

    public R49IntakeGateService(
            R49IntakeGateRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            Clock clock) {
        this(
                repository,
                objectMapper,
                hmacKey,
                clock,
                DEFAULT_RATE_BUCKET_CAPACITY,
                DEFAULT_RATE_REFILL_PER_SECOND);
    }

    public R49IntakeGateService(
            R49IntakeGateRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            Clock clock,
            int rateBucketCapacity,
            double rateRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 key must be at least 32 bytes");
        }
        if (rateBucketCapacity < 1) {
            throw new IllegalArgumentException("rateBucketCapacity must be >= 1");
        }
        this.hmacKey = hmacKey.clone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateBucketCapacity = rateBucketCapacity;
        this.rateRefillPerSecond = rateRefillPerSecond;
    }

    public GateMutationResult createGate(
            String tenantId,
            String actorId,
            String idempotencyKey,
            CreateGateRequest request,
            String correlationId) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        String actor = requireNonBlank(actorId, "ACTOR_REQUIRED", "Actor ID is required", 128);
        String corrId = normalizeCorrelationId(correlationId);

        enforceRateLimit(tenant);
        enforceCircuitClosed(tenant);

        try {
            String idemKey =
                    requireNonBlank(
                            idempotencyKey,
                            "IDEMPOTENCY_KEY_REQUIRED",
                            "Idempotency-Key header is required",
                            128);
            if (request == null) {
                throw new R49GateException(400, "INVALID_REQUEST", "Request body is required");
            }

            String gateName = validateGateName(request.gateName());
            String channel = validateIntakeChannel(request.intakeChannel());
            String strategy = validateBoundaryStrategy(request.boundaryStrategy());
            int confidencePct = validateConfidencePct(request.confidenceThresholdPct());
            int maxSplitDocs = validateMaxSplitDocuments(request.maxSplitDocuments());
            boolean quarantineOnLow =
                    request.quarantineOnLowConfidence() == null
                            || request.quarantineOnLowConfidence();
            String status = "ACTIVE";

            String payloadSha256 =
                    computePayloadSha256(
                            tenant,
                            gateName,
                            channel,
                            strategy,
                            confidencePct,
                            maxSplitDocs,
                            quarantineOnLow,
                            status);

            String expectedHmac = computePolicyHmac(tenant, payloadSha256);
            String verifiedHmac = verifyOrComputeHmac(request.gatePolicyHmac(), expectedHmac);

            Optional<IntakeGateRecord> existingOpt =
                    repository.findByIdempotencyKey(tenant, idemKey);
            if (existingOpt.isPresent()) {
                IntakeGateRecord existing = existingOpt.get();
                if (constantTimeEquals(existing.payloadSha256(), payloadSha256)) {
                    CloudEventEnvelope event =
                            buildCloudEvent(
                                    "stirling.pdf.intake_gate.replayed.v1",
                                    tenant,
                                    existing.id(),
                                    corrId,
                                    existing);
                    repository.appendUsage(
                            buildUsage(
                                    tenant,
                                    existing.id(),
                                    "CREATE_REPLAY",
                                    actor,
                                    idemKey,
                                    existing.maxSplitDocuments(),
                                    200,
                                    event.type(),
                                    corrId));
                    recordSuccess(tenant);
                    return new GateMutationResult(existing, true, 200, event);
                }
                throw new R49GateException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different request payload");
            }

            Instant now = clock.instant();
            String id = "r49g_" + UUID.randomUUID().toString().replace("-", "");
            IntakeGateRecord record =
                    new IntakeGateRecord(
                            id,
                            tenant,
                            idemKey,
                            gateName,
                            channel,
                            strategy,
                            confidencePct,
                            maxSplitDocs,
                            quarantineOnLow,
                            verifiedHmac,
                            status,
                            payloadSha256,
                            1,
                            actor,
                            now,
                            now);

            IntakeGateRecord saved = repository.insert(record);
            CloudEventEnvelope event =
                    buildCloudEvent(
                            "stirling.pdf.intake_gate.created.v1",
                            tenant,
                            saved.id(),
                            corrId,
                            saved);
            repository.appendUsage(
                    buildUsage(
                            tenant,
                            saved.id(),
                            "CREATE",
                            actor,
                            idemKey,
                            saved.maxSplitDocuments(),
                            201,
                            event.type(),
                            corrId));
            broadcastEvent(tenant, event);
            recordSuccess(tenant);
            return new GateMutationResult(saved, false, 201, event);
        } catch (R49GateException ex) {
            recordFailureIfApplicable(tenant, ex);
            throw ex;
        }
    }

    public IntakeGateRecord getGate(
            String tenantId, String actorId, String gateId, String correlationId) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        String actor = requireNonBlank(actorId, "ACTOR_REQUIRED", "Actor ID is required", 128);
        String id = requireNonBlank(gateId, "GATE_ID_REQUIRED", "Gate ID is required", 64);
        String corrId = normalizeCorrelationId(correlationId);

        enforceRateLimit(tenant);
        enforceCircuitClosed(tenant);

        IntakeGateRecord gate =
                repository
                        .findById(tenant, id)
                        .orElseThrow(
                                () ->
                                        new R49GateException(
                                                404,
                                                "GATE_NOT_FOUND",
                                                "Intake gate not found for tenant"));
        repository.appendUsage(
                buildUsage(
                        tenant,
                        gate.id(),
                        "READ",
                        actor,
                        null,
                        gate.maxSplitDocuments(),
                        200,
                        "stirling.pdf.intake_gate.read.v1",
                        corrId));
        recordSuccess(tenant);
        return gate;
    }

    public List<IntakeGateRecord> listGates(
            String tenantId, String statusFilter, int limit, int offset) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        enforceRateLimit(tenant);
        enforceCircuitClosed(tenant);

        String normalizedStatus = null;
        if (statusFilter != null && !statusFilter.isBlank()) {
            normalizedStatus = validateStatus(statusFilter);
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        List<IntakeGateRecord> list =
                repository.listByTenant(tenant, normalizedStatus, safeLimit, safeOffset);
        recordSuccess(tenant);
        return list;
    }

    public GateMutationResult updateGate(
            String tenantId,
            String actorId,
            String gateId,
            UpdateGateRequest request,
            String correlationId) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        String actor = requireNonBlank(actorId, "ACTOR_REQUIRED", "Actor ID is required", 128);
        String id = requireNonBlank(gateId, "GATE_ID_REQUIRED", "Gate ID is required", 64);
        String corrId = normalizeCorrelationId(correlationId);

        enforceRateLimit(tenant);
        enforceCircuitClosed(tenant);

        try {
            if (request == null
                    || request.expectedVersion() == null
                    || request.expectedVersion() < 1) {
                throw new R49GateException(
                        400,
                        "EXPECTED_VERSION_REQUIRED",
                        "expectedVersion (>= 1) is required for optimistic locking");
            }

            IntakeGateRecord existing =
                    repository
                            .findById(tenant, id)
                            .orElseThrow(
                                    () ->
                                            new R49GateException(
                                                    404,
                                                    "GATE_NOT_FOUND",
                                                    "Intake gate not found for tenant"));

            if (existing.version() != request.expectedVersion()) {
                throw new R49GateException(
                        409,
                        "VERSION_CONFLICT",
                        "Gate version mismatch; expected "
                                + request.expectedVersion()
                                + " but current is "
                                + existing.version());
            }

            String gateName =
                    request.gateName() == null
                            ? existing.gateName()
                            : validateGateName(request.gateName());
            String channel =
                    request.intakeChannel() == null
                            ? existing.intakeChannel()
                            : validateIntakeChannel(request.intakeChannel());
            String strategy =
                    request.boundaryStrategy() == null
                            ? existing.boundaryStrategy()
                            : validateBoundaryStrategy(request.boundaryStrategy());
            int confidencePct =
                    request.confidenceThresholdPct() == null
                            ? existing.confidenceThresholdPct()
                            : validateConfidencePct(request.confidenceThresholdPct());
            int maxSplitDocs =
                    request.maxSplitDocuments() == null
                            ? existing.maxSplitDocuments()
                            : validateMaxSplitDocuments(request.maxSplitDocuments());
            boolean quarantineOnLow =
                    request.quarantineOnLowConfidence() == null
                            ? existing.quarantineOnLowConfidence()
                            : request.quarantineOnLowConfidence();
            String status =
                    request.status() == null ? existing.status() : validateStatus(request.status());

            String payloadSha256 =
                    computePayloadSha256(
                            tenant,
                            gateName,
                            channel,
                            strategy,
                            confidencePct,
                            maxSplitDocs,
                            quarantineOnLow,
                            status);

            String expectedHmac = computePolicyHmac(tenant, payloadSha256);
            String verifiedHmac = verifyOrComputeHmac(request.gatePolicyHmac(), expectedHmac);

            Instant now = clock.instant();
            IntakeGateRecord updated =
                    new IntakeGateRecord(
                            existing.id(),
                            tenant,
                            existing.idempotencyKey(),
                            gateName,
                            channel,
                            strategy,
                            confidencePct,
                            maxSplitDocs,
                            quarantineOnLow,
                            verifiedHmac,
                            status,
                            payloadSha256,
                            existing.version() + 1,
                            existing.createdBy(),
                            existing.createdAt(),
                            now);

            boolean saved = repository.updateOptimistic(updated, request.expectedVersion());
            if (!saved) {
                throw new R49GateException(
                        409,
                        "VERSION_CONFLICT",
                        "Concurrent modification detected while updating intake gate");
            }

            CloudEventEnvelope event =
                    buildCloudEvent(
                            "stirling.pdf.intake_gate.updated.v1",
                            tenant,
                            updated.id(),
                            corrId,
                            updated);
            repository.appendUsage(
                    buildUsage(
                            tenant,
                            updated.id(),
                            "UPDATE",
                            actor,
                            null,
                            updated.maxSplitDocuments(),
                            200,
                            event.type(),
                            corrId));
            broadcastEvent(tenant, event);
            recordSuccess(tenant);
            return new GateMutationResult(updated, false, 200, event);
        } catch (R49GateException ex) {
            recordFailureIfApplicable(tenant, ex);
            throw ex;
        }
    }

    public void deleteGate(String tenantId, String actorId, String gateId, String correlationId) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        requireNonBlank(actorId, "ACTOR_REQUIRED", "Actor ID is required", 128);
        String id = requireNonBlank(gateId, "GATE_ID_REQUIRED", "Gate ID is required", 64);
        String corrId = normalizeCorrelationId(correlationId);

        enforceRateLimit(tenant);
        enforceCircuitClosed(tenant);

        IntakeGateRecord existing =
                repository
                        .findById(tenant, id)
                        .orElseThrow(
                                () ->
                                        new R49GateException(
                                                404,
                                                "GATE_NOT_FOUND",
                                                "Intake gate not found for tenant"));

        boolean deleted = repository.deleteById(tenant, id);
        if (!deleted) {
            throw new R49GateException(404, "GATE_NOT_FOUND", "Intake gate not found for tenant");
        }

        CloudEventEnvelope event =
                buildCloudEvent(
                        "stirling.pdf.intake_gate.deleted.v1",
                        tenant,
                        existing.id(),
                        corrId,
                        existing);
        broadcastEvent(tenant, event);
        recordSuccess(tenant);
    }

    public List<IntakeUsageRecord> listUsage(String tenantId, String gateId, int limit) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        String id = requireNonBlank(gateId, "GATE_ID_REQUIRED", "Gate ID is required", 64);

        enforceRateLimit(tenant);
        enforceCircuitClosed(tenant);

        if (repository.findById(tenant, id).isEmpty()) {
            throw new R49GateException(404, "GATE_NOT_FOUND", "Intake gate not found for tenant");
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        List<IntakeUsageRecord> usage = repository.listUsage(tenant, id, safeLimit);
        recordSuccess(tenant);
        return usage;
    }

    public SseEmitter subscribeEvents(String tenantId) {
        String tenant = requireNonBlank(tenantId, "TENANT_REQUIRED", "Tenant ID is required", 128);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(30).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(tenant, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());
        return emitter;
    }

    public String computePayloadSha256(
            String tenantId,
            String gateName,
            String intakeChannel,
            String boundaryStrategy,
            int confidenceThresholdPct,
            int maxSplitDocuments,
            boolean quarantineOnLowConfidence,
            String status) {
        String canonical =
                String.join(
                        "|",
                        tenantId,
                        gateName,
                        intakeChannel,
                        boundaryStrategy,
                        Integer.toString(confidenceThresholdPct),
                        Integer.toString(maxSplitDocuments),
                        Boolean.toString(quarantineOnLowConfidence),
                        status);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public String computePolicyHmac(String tenantId, String payloadSha256) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALGORITHM));
            byte[] bytes =
                    mac.doFinal((tenantId + ":" + payloadSha256).getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(bytes);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    /** Records an explicit failure for the tenant circuit breaker (also useful for testing). */
    public void recordCircuitFailure(String tenantId) {
        CircuitState state = circuitBreakers.computeIfAbsent(tenantId, k -> new CircuitState());
        state.recordFailure(clock.instant());
    }

    private String verifyOrComputeHmac(String providedHmac, String expectedHmac) {
        if (providedHmac == null || providedHmac.isBlank()) {
            return expectedHmac;
        }
        String normalized = providedHmac.trim().toLowerCase(Locale.ROOT);
        if (!constantTimeEquals(normalized, expectedHmac)) {
            throw new R49GateException(
                    400,
                    "INVALID_POLICY_HMAC",
                    "Provided gatePolicyHmac failed constant-time HMAC-SHA256 verification");
        }
        return expectedHmac;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private String validateGateName(String value) {
        return requireNonBlank(value, "INVALID_GATE_NAME", "gateName must not be blank", 255);
    }

    private String validateIntakeChannel(String value) {
        String normalized =
                requireNonBlank(
                                value,
                                "INVALID_INTAKE_CHANNEL",
                                "intakeChannel must not be blank",
                                32)
                        .toUpperCase(Locale.ROOT);
        if (!R49IntakeGateModels.VALID_INTAKE_CHANNELS.contains(normalized)) {
            throw new R49GateException(
                    400,
                    "INVALID_INTAKE_CHANNEL",
                    "intakeChannel must be one of EMAIL_INGEST, S3_DROP, API_UPLOAD, WATCHED_FOLDER");
        }
        return normalized;
    }

    private String validateBoundaryStrategy(String value) {
        String normalized =
                requireNonBlank(
                                value,
                                "INVALID_BOUNDARY_STRATEGY",
                                "boundaryStrategy must not be blank",
                                32)
                        .toUpperCase(Locale.ROOT);
        if (!R49IntakeGateModels.VALID_BOUNDARY_STRATEGIES.contains(normalized)) {
            throw new R49GateException(
                    400,
                    "INVALID_BOUNDARY_STRATEGY",
                    "boundaryStrategy must be one of QR_SEPARATOR, BLANK_PAGE, NEURAL_HEADER, FIXED_PAGE_COUNT");
        }
        return normalized;
    }

    private int validateConfidencePct(Integer value) {
        if (value == null
                || value < R49IntakeGateModels.MIN_CONFIDENCE_THRESHOLD_PCT
                || value > R49IntakeGateModels.MAX_CONFIDENCE_THRESHOLD_PCT) {
            throw new R49GateException(
                    400,
                    "INVALID_CONFIDENCE_THRESHOLD",
                    "confidenceThresholdPct must be between 50 and 100");
        }
        return value;
    }

    private int validateMaxSplitDocuments(Integer value) {
        if (value == null
                || value < R49IntakeGateModels.MIN_MAX_SPLIT_DOCUMENTS
                || value > R49IntakeGateModels.MAX_MAX_SPLIT_DOCUMENTS) {
            throw new R49GateException(
                    400,
                    "INVALID_MAX_SPLIT_DOCUMENTS",
                    "maxSplitDocuments must be between 1 and 500");
        }
        return value;
    }

    private String validateStatus(String value) {
        String normalized =
                requireNonBlank(value, "INVALID_STATUS", "status must not be blank", 32)
                        .toUpperCase(Locale.ROOT);
        if (!R49IntakeGateModels.VALID_STATUSES.contains(normalized)) {
            throw new R49GateException(
                    400, "INVALID_STATUS", "status must be one of ACTIVE, PAUSED, QUARANTINED");
        }
        return normalized;
    }

    private static String requireNonBlank(
            String value, String errorCode, String message, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new R49GateException(400, errorCode, message);
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new R49GateException(
                    400, errorCode, message + " (exceeds max length " + maxLength + ")");
        }
        return trimmed;
    }

    private static String normalizeCorrelationId(String correlationId) {
        return (correlationId == null || correlationId.isBlank())
                ? UUID.randomUUID().toString()
                : correlationId.trim();
    }

    private void enforceCircuitClosed(String tenantId) {
        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null && state.isOpen(clock.instant())) {
            throw new R49GateException(
                    503,
                    "CIRCUIT_OPEN",
                    "Tenant circuit breaker is open after repeated failures",
                    true);
        }
    }

    private void recordFailureIfApplicable(String tenantId, R49GateException ex) {
        if (ex.getHttpStatus() >= 400 && ex.getHttpStatus() != 429 && ex.getHttpStatus() != 503) {
            recordCircuitFailure(tenantId);
        }
    }

    private void recordSuccess(String tenantId) {
        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null) {
            state.reset();
        }
    }

    private void enforceRateLimit(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k ->
                                new TokenBucket(
                                        rateBucketCapacity, rateRefillPerSecond, clock.instant()));
        if (!bucket.tryConsume(clock.instant())) {
            throw new R49GateException(
                    429,
                    "RATE_LIMITED",
                    "Adaptive token-bucket rate limit exceeded for tenant",
                    true);
        }
    }

    private CloudEventEnvelope buildCloudEvent(
            String type,
            String tenantId,
            String gateId,
            String correlationId,
            IntakeGateRecord gate) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("gateId", gate.id());
        data.put("gateName", gate.gateName());
        data.put("intakeChannel", gate.intakeChannel());
        data.put("boundaryStrategy", gate.boundaryStrategy());
        data.put("confidenceThresholdPct", gate.confidenceThresholdPct());
        data.put("maxSplitDocuments", gate.maxSplitDocuments());
        data.put("quarantineOnLowConfidence", gate.quarantineOnLowConfidence());
        data.put("status", gate.status());
        data.put("version", gate.version());
        data.put("payloadSha256", gate.payloadSha256());

        return new CloudEventEnvelope(
                R49IntakeGateModels.CLOUDEVENTS_SPEC_VERSION,
                UUID.randomUUID().toString(),
                R49IntakeGateModels.CLOUDEVENTS_SOURCE,
                type,
                "application/json",
                clock.instant().toString(),
                gateId,
                tenantId,
                correlationId,
                data);
    }

    private IntakeUsageRecord buildUsage(
            String tenantId,
            String gateId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxSplitDocuments,
            int httpStatus,
            String eventType,
            String correlationId) {
        return new IntakeUsageRecord(
                "r49u_" + UUID.randomUUID().toString().replace("-", ""),
                tenantId,
                gateId,
                operation,
                actorId,
                idempotencyKey,
                maxSplitDocuments,
                httpStatus,
                eventType,
                correlationId,
                clock.instant());
    }

    private void broadcastEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(event);
        } catch (JacksonException ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().id(event.id()).name(event.type()).data(json));
            } catch (IOException ex) {
                list.remove(emitter);
            }
        }
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }

    private static final class CircuitState {
        private int failures;
        private Instant windowStart = Instant.EPOCH;
        private Instant openUntil = Instant.EPOCH;

        synchronized boolean isOpen(Instant now) {
            if (openUntil.isAfter(now)) {
                return true;
            }
            if (!windowStart.equals(Instant.EPOCH)
                    && Duration.between(windowStart, now).compareTo(DEFAULT_CB_WINDOW) > 0) {
                failures = 0;
                windowStart = Instant.EPOCH;
                openUntil = Instant.EPOCH;
            }
            return false;
        }

        synchronized void recordFailure(Instant now) {
            if (windowStart.equals(Instant.EPOCH)
                    || Duration.between(windowStart, now).compareTo(DEFAULT_CB_WINDOW) > 0) {
                windowStart = now;
                failures = 1;
            } else {
                failures++;
            }
            if (failures >= DEFAULT_CB_FAILURE_THRESHOLD) {
                openUntil = now.plus(DEFAULT_CB_WINDOW);
            }
        }

        synchronized void reset() {
            failures = 0;
            windowStart = Instant.EPOCH;
            openUntil = Instant.EPOCH;
        }
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private Instant lastRefill;

        TokenBucket(int capacity, double refillPerSecond, Instant now) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefill = now;
        }

        synchronized boolean tryConsume(Instant now) {
            double elapsedSeconds =
                    Math.max(0.0, Duration.between(lastRefill, now).toMillis() / 1000.0);
            if (elapsedSeconds > 0.0) {
                tokens = Math.min(capacity, tokens + (elapsedSeconds * refillPerSecond));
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
