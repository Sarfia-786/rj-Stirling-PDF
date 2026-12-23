package stirling.software.SPDF.r55acroform;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r55acroform.R55AcroFormModels.AcroFormTemplateRecord;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.CloudEventEnvelope;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.CreateAcroFormRequest;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.FlattenMode;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.FormStatus;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.R55AcroFormException;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.ServiceResult;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.UpdateAcroFormRequest;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F55 (Interactive AcroForm Builder & Flatten). Enforces validation,
 * idempotency replay/conflict checks, SHA-256 payload hashing, HMAC-SHA256 form integrity sealing,
 * optimistic locking, per-tenant token-bucket rate limiting, circuit breaking, and SSE CloudEvents.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R55AcroFormService {

    private static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/interactive-acroform-builder-flatten";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_DURATION_MS = 30_000L;

    private final R55AcroFormRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacSecret;
    private final double maxTokens;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    @Autowired
    public R55AcroFormService(
            R55AcroFormRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r55.acroform.hmac-secret:${stirling.documents.hmac-secret}}")
                    String hmacSecretValue,
            @Value("${stirling.r55.acroform.rate-limit.capacity:60.0}") double maxTokens,
            @Value("${stirling.r55.acroform.rate-limit.refill-per-sec:10.0}")
                    double refillTokensPerSecond) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                hmacSecretValue.getBytes(StandardCharsets.UTF_8),
                maxTokens,
                refillTokensPerSecond);
    }

    public R55AcroFormService(
            R55AcroFormRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            byte[] hmacSecret,
            double maxTokens,
            double refillTokensPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacSecret == null || hmacSecret.length < 16) {
            throw new IllegalArgumentException("hmacSecret must be at least 16 bytes");
        }
        this.hmacSecret = hmacSecret.clone();
        this.maxTokens = Math.max(1.0, maxTokens);
        this.refillTokensPerSecond = Math.max(0.0001, refillTokensPerSecond);
    }

    public ServiceResult<AcroFormTemplateRecord> createTemplate(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateAcroFormRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R55AcroFormException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String formName = validateFormName(request.formName());
        int fieldCount = validateFieldCount(request.fieldCount());
        FlattenMode flattenMode = parseFlattenMode(request.flattenMode());
        boolean enableCalculationJs = Boolean.TRUE.equals(request.enableCalculationJs());
        String schemaSha256 = validateSchemaSha256(request.schemaSha256());

        String canonicalPayload =
                canonicalCreatePayload(
                        formName, fieldCount, flattenMode, enableCalculationJs, schemaSha256);
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<AcroFormTemplateRecord> existing =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> repository.findTemplateByIdempotencyKey(tenantId, idempotencyKey));
        if (existing.isPresent()) {
            AcroFormTemplateRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new R55AcroFormException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload",
                        false);
            }
            return new ServiceResult<>(200, prev, true);
        }

        Instant now = Instant.now(clock);
        String id = "af_" + UUID.randomUUID().toString().replace("-", "");
        FormStatus initialStatus = FormStatus.DRAFT;
        String formHmac =
                computeFormHmac(
                        tenantId,
                        id,
                        formName,
                        fieldCount,
                        flattenMode,
                        enableCalculationJs,
                        schemaSha256,
                        initialStatus,
                        1);

        AcroFormTemplateRecord record =
                new AcroFormTemplateRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        formName,
                        fieldCount,
                        flattenMode,
                        enableCalculationJs,
                        schemaSha256,
                        formHmac,
                        initialStatus,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        AcroFormTemplateRecord saved =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            AcroFormTemplateRecord inserted = repository.insertTemplate(record);
                            repository.insertUsage(
                                    new UsageLedgerRecord(
                                            "use_" + UUID.randomUUID().toString().replace("-", ""),
                                            tenantId,
                                            inserted.id(),
                                            "CREATE",
                                            actorId,
                                            idempotencyKey,
                                            inserted.fieldCount(),
                                            201,
                                            "stirling.r55.acroform.created.v1",
                                            correlationId,
                                            now));
                            return inserted;
                        });

        publishEvent(
                tenantId,
                "stirling.r55.acroform.created.v1",
                correlationId,
                Map.of(
                        "formId", saved.id(),
                        "formName", saved.formName(),
                        "fieldCount", saved.fieldCount(),
                        "flattenMode", saved.flattenMode().name(),
                        "status", saved.status().name(),
                        "version", saved.version()));
        return new ServiceResult<>(201, saved, false);
    }

    public List<AcroFormTemplateRecord> listTemplates(String tenantId, int limit, int offset) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listTemplates(tenantId, limit, offset));
    }

    public AcroFormTemplateRecord getTemplate(
            String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R55AcroFormException(400, "INVALID_ID", "Template ID is required", false);
        }
        return executeWithCircuitBreaker(
                tenantId,
                () ->
                        repository
                                .findTemplateById(tenantId, id.trim())
                                .orElseThrow(
                                        () ->
                                                new R55AcroFormException(
                                                        404,
                                                        "TEMPLATE_NOT_FOUND",
                                                        "AcroForm template not found: " + id,
                                                        false)));
    }

    public AcroFormTemplateRecord updateTemplate(
            String tenantId,
            String actorId,
            String id,
            UpdateAcroFormRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R55AcroFormException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }
        if (request.version() == null || request.version() < 1) {
            throw new R55AcroFormException(
                    400, "INVALID_VERSION", "Expected version >= 1 is required", false);
        }

        AcroFormTemplateRecord current = getTemplate(tenantId, actorId, id, correlationId);
        if (current.version() != request.version()) {
            throw new R55AcroFormException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Template version mismatch: expected "
                            + request.version()
                            + " but current is "
                            + current.version(),
                    false);
        }

        String nextFormName =
                request.formName() == null
                        ? current.formName()
                        : validateFormName(request.formName());
        int nextFieldCount =
                request.fieldCount() == null
                        ? current.fieldCount()
                        : validateFieldCount(request.fieldCount());
        FlattenMode nextFlattenMode =
                request.flattenMode() == null
                        ? current.flattenMode()
                        : parseFlattenMode(request.flattenMode());
        boolean nextCalcJs =
                request.enableCalculationJs() == null
                        ? current.enableCalculationJs()
                        : request.enableCalculationJs();
        String nextSchemaSha =
                request.schemaSha256() == null
                        ? current.schemaSha256()
                        : validateSchemaSha256(request.schemaSha256());
        FormStatus nextStatus =
                request.status() == null ? current.status() : parseStatus(request.status());

        int nextVersion = current.version() + 1;
        Instant now = Instant.now(clock);
        String nextPayloadSha =
                sha256Hex(
                        canonicalCreatePayload(
                                nextFormName,
                                nextFieldCount,
                                nextFlattenMode,
                                nextCalcJs,
                                nextSchemaSha));
        String nextHmac =
                computeFormHmac(
                        tenantId,
                        current.id(),
                        nextFormName,
                        nextFieldCount,
                        nextFlattenMode,
                        nextCalcJs,
                        nextSchemaSha,
                        nextStatus,
                        nextVersion);

        AcroFormTemplateRecord updated =
                new AcroFormTemplateRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        nextFormName,
                        nextFieldCount,
                        nextFlattenMode,
                        nextCalcJs,
                        nextSchemaSha,
                        nextHmac,
                        nextStatus,
                        nextPayloadSha,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        boolean ok =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            boolean applied =
                                    repository.updateTemplateOptimistic(updated, request.version());
                            if (applied) {
                                repository.insertUsage(
                                        new UsageLedgerRecord(
                                                "use_"
                                                        + UUID.randomUUID()
                                                                .toString()
                                                                .replace("-", ""),
                                                tenantId,
                                                updated.id(),
                                                "UPDATE",
                                                actorId,
                                                updated.idempotencyKey(),
                                                updated.fieldCount(),
                                                200,
                                                "stirling.r55.acroform.updated.v1",
                                                correlationId,
                                                now));
                            }
                            return applied;
                        });
        if (!ok) {
            throw new R55AcroFormException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Template was modified concurrently; retry with latest version",
                    false);
        }

        publishEvent(
                tenantId,
                "stirling.r55.acroform.updated.v1",
                correlationId,
                Map.of(
                        "formId", updated.id(),
                        "formName", updated.formName(),
                        "fieldCount", updated.fieldCount(),
                        "flattenMode", updated.flattenMode().name(),
                        "status", updated.status().name(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteTemplate(String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R55AcroFormException(400, "INVALID_ID", "Template ID is required", false);
        }
        boolean deleted =
                executeWithCircuitBreaker(
                        tenantId, () -> repository.deleteTemplate(tenantId, id.trim()));
        if (!deleted) {
            throw new R55AcroFormException(
                    404, "TEMPLATE_NOT_FOUND", "AcroForm template not found: " + id, false);
        }
        publishEvent(
                tenantId,
                "stirling.r55.acroform.deleted.v1",
                correlationId,
                Map.of("formId", id.trim(), "deletedBy", actorId));
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String formId, int limit) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listUsage(tenantId, formId, limit));
    }

    public SseEmitter subscribeEvents(String tenantId) {
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(tenantId, ignored -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());
        return emitter;
    }

    public void recordBackendFailure(String tenantId) {
        CircuitState state =
                circuitBreakers.computeIfAbsent(tenantId, ignored -> new CircuitState());
        int failures = state.consecutiveFailures.incrementAndGet();
        if (failures >= CIRCUIT_FAILURE_THRESHOLD) {
            state.openUntilEpochMs.set(clock.millis() + CIRCUIT_OPEN_DURATION_MS);
        }
    }

    private void recordBackendSuccess(String tenantId) {
        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null) {
            state.consecutiveFailures.set(0);
            state.openUntilEpochMs.set(0L);
        }
    }

    private void enforceGuardrails(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        ignored ->
                                new TokenBucket(maxTokens, refillTokensPerSecond, clock.millis()));
        if (!bucket.tryConsume(clock.millis())) {
            throw new R55AcroFormException(
                    429,
                    "RATE_LIMITED",
                    "Too many AcroForm requests for tenant; retry later",
                    true);
        }

        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null && clock.millis() < state.openUntilEpochMs.get()) {
            throw new R55AcroFormException(
                    503,
                    "CIRCUIT_OPEN",
                    "AcroForm backend circuit breaker is open; retry later",
                    true);
        }
    }

    private <T> T executeWithCircuitBreaker(String tenantId, CheckedSupplier<T> supplier) {
        try {
            T result = supplier.get();
            recordBackendSuccess(tenantId);
            return result;
        } catch (R55AcroFormException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
    }

    private void publishEvent(
            String tenantId, String eventType, String correlationId, Map<String, Object> data) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        EVENT_SOURCE,
                        eventType,
                        Instant.now(clock).toString(),
                        "application/json",
                        tenantId,
                        correlationId,
                        new LinkedHashMap<>(data));
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventType).data(json));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    private String computeFormHmac(
            String tenantId,
            String id,
            String formName,
            int fieldCount,
            FlattenMode flattenMode,
            boolean enableCalculationJs,
            String schemaSha256,
            FormStatus status,
            int version) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        id,
                        formName,
                        Integer.toString(fieldCount),
                        flattenMode.name(),
                        Boolean.toString(enableCalculationJs),
                        schemaSha256,
                        status.name(),
                        Integer.toString(version));
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacSecret, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", ex);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String canonicalCreatePayload(
            String formName,
            int fieldCount,
            FlattenMode flattenMode,
            boolean enableCalculationJs,
            String schemaSha256) {
        return String.join(
                "|",
                formName,
                Integer.toString(fieldCount),
                flattenMode.name(),
                Boolean.toString(enableCalculationJs),
                schemaSha256);
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw new R55AcroFormException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required", false);
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw new R55AcroFormException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters",
                    false);
        }
        return trimmed;
    }

    private static String validateFormName(String formName) {
        if (formName == null || formName.isBlank()) {
            throw new R55AcroFormException(400, "INVALID_FORM_NAME", "formName is required", false);
        }
        String trimmed = formName.trim();
        if (trimmed.length() > 255) {
            throw new R55AcroFormException(
                    400, "INVALID_FORM_NAME", "formName must be at most 255 characters", false);
        }
        return trimmed;
    }

    private static int validateFieldCount(Integer fieldCount) {
        if (fieldCount == null || fieldCount < 1 || fieldCount > 500) {
            throw new R55AcroFormException(
                    400,
                    "INVALID_FIELD_COUNT",
                    "fieldCount must be between 1 and 500 inclusive",
                    false);
        }
        return fieldCount;
    }

    private static String validateSchemaSha256(String schemaSha256) {
        if (schemaSha256 == null || !SHA256_HEX_PATTERN.matcher(schemaSha256.trim()).matches()) {
            throw new R55AcroFormException(
                    400,
                    "INVALID_SCHEMA_SHA256",
                    "schemaSha256 must be a 64-character hexadecimal SHA-256 digest",
                    false);
        }
        return schemaSha256.trim().toLowerCase(Locale.ROOT);
    }

    private static FlattenMode parseFlattenMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R55AcroFormException(
                    400, "INVALID_FLATTEN_MODE", "flattenMode is required", false);
        }
        try {
            return FlattenMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R55AcroFormException(
                    400, "INVALID_FLATTEN_MODE", "Unsupported flattenMode: " + raw, false);
        }
    }

    private static FormStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R55AcroFormException(400, "INVALID_STATUS", "status is required", false);
        }
        try {
            return FormStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R55AcroFormException(
                    400, "INVALID_STATUS", "Unsupported status: " + raw, false);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get();
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerMs;
        private double tokens;
        private long lastRefillMs;

        TokenBucket(double capacity, double refillPerSecond, long nowMs) {
            this.capacity = capacity;
            this.refillPerMs = refillPerSecond / 1000.0;
            this.tokens = capacity;
            this.lastRefillMs = nowMs;
        }

        synchronized boolean tryConsume(long nowMs) {
            long elapsed = Math.max(0L, nowMs - lastRefillMs);
            if (elapsed > 0L) {
                tokens = Math.min(capacity, tokens + elapsed * refillPerMs);
                lastRefillMs = nowMs;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private static final class CircuitState {
        final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        final AtomicLong openUntilEpochMs = new AtomicLong(0L);
    }
}
