package stirling.software.SPDF.r63binder;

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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r63binder.R63BinderModels.BinderMode;
import stirling.software.SPDF.r63binder.R63BinderModels.BinderStatus;
import stirling.software.SPDF.r63binder.R63BinderModels.ClosingBinderRecord;
import stirling.software.SPDF.r63binder.R63BinderModels.CloudEventEnvelope;
import stirling.software.SPDF.r63binder.R63BinderModels.CreateBinderRequest;
import stirling.software.SPDF.r63binder.R63BinderModels.R63BinderException;
import stirling.software.SPDF.r63binder.R63BinderModels.ServiceResult;
import stirling.software.SPDF.r63binder.R63BinderModels.UpdateBinderRequest;
import stirling.software.SPDF.r63binder.R63BinderModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F63 (Portfolio & Closing-Binder Assembler). Enforces validation,
 * idempotency replay/conflict checks, SHA-256 payload hashing, HMAC-SHA256 manifest sealing,
 * optimistic locking, per-tenant token-bucket rate limiting, circuit breaking, and SSE CloudEvents.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R63BinderService {

    private static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/portfolio-closing-binder-assembler";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_DURATION_MS = 30_000L;

    private final R63BinderRepository repository;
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
    public R63BinderService(
            R63BinderRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r63.binder.hmac-secret:${stirling.documents.hmac-secret}}")
                    String hmacSecretValue,
            @Value("${stirling.r63.binder.rate-limit.capacity:60.0}") double maxTokens,
            @Value("${stirling.r63.binder.rate-limit.refill-per-sec:10.0}")
                    double refillTokensPerSecond) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                hmacSecretValue.getBytes(StandardCharsets.UTF_8),
                maxTokens,
                refillTokensPerSecond);
    }

    public R63BinderService(
            R63BinderRepository repository,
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

    public ServiceResult<ClosingBinderRecord> createBinder(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateBinderRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R63BinderException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String binderTitle = validateBinderTitle(request.binderTitle());
        BinderMode binderMode = parseBinderMode(request.binderMode());
        int documentCount = validateDocumentCount(request.documentCount());
        boolean includeBatesIndex =
                request.includeBatesIndex() == null || request.includeBatesIndex();
        boolean includeCoverTabs = request.includeCoverTabs() == null || request.includeCoverTabs();

        String canonicalPayload =
                canonicalCreatePayload(
                        binderTitle,
                        binderMode,
                        documentCount,
                        includeBatesIndex,
                        includeCoverTabs);
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<ClosingBinderRecord> existing =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> repository.findBinderByIdempotencyKey(tenantId, idempotencyKey));
        if (existing.isPresent()) {
            ClosingBinderRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new R63BinderException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload",
                        false);
            }
            return new ServiceResult<>(200, prev, true);
        }

        Instant now = Instant.now(clock);
        String id = "bnd_" + UUID.randomUUID().toString().replace("-", "");
        BinderStatus initialStatus = BinderStatus.DRAFT;
        String manifestHmac =
                computeManifestHmac(
                        tenantId,
                        id,
                        binderTitle,
                        binderMode,
                        documentCount,
                        includeBatesIndex,
                        includeCoverTabs,
                        initialStatus,
                        1);

        ClosingBinderRecord record =
                new ClosingBinderRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        binderTitle,
                        binderMode,
                        documentCount,
                        includeBatesIndex,
                        includeCoverTabs,
                        manifestHmac,
                        initialStatus,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        ClosingBinderRecord saved =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            ClosingBinderRecord inserted = repository.insertBinder(record);
                            repository.insertUsage(
                                    new UsageLedgerRecord(
                                            "use_" + UUID.randomUUID().toString().replace("-", ""),
                                            tenantId,
                                            inserted.id(),
                                            "CREATE",
                                            actorId,
                                            idempotencyKey,
                                            inserted.documentCount(),
                                            201,
                                            "stirling.r63.closing_binder.created.v1",
                                            correlationId,
                                            now));
                            return inserted;
                        });

        publishEvent(
                tenantId,
                "stirling.r63.closing_binder.created.v1",
                correlationId,
                Map.of(
                        "binderId", saved.id(),
                        "binderTitle", saved.binderTitle(),
                        "binderMode", saved.binderMode().name(),
                        "documentCount", saved.documentCount(),
                        "status", saved.status().name(),
                        "version", saved.version()));
        return new ServiceResult<>(201, saved, false);
    }

    public List<ClosingBinderRecord> listBinders(String tenantId, int limit, int offset) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listBinders(tenantId, limit, offset));
    }

    public ClosingBinderRecord getBinder(
            String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R63BinderException(400, "INVALID_ID", "Closing binder ID is required", false);
        }
        return executeWithCircuitBreaker(
                tenantId,
                () ->
                        repository
                                .findBinderById(tenantId, id.trim())
                                .orElseThrow(
                                        () ->
                                                new R63BinderException(
                                                        404,
                                                        "BINDER_NOT_FOUND",
                                                        "Closing binder not found: " + id,
                                                        false)));
    }

    public ClosingBinderRecord updateBinder(
            String tenantId,
            String actorId,
            String id,
            UpdateBinderRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R63BinderException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }
        if (request.version() == null || request.version() < 1) {
            throw new R63BinderException(
                    400, "INVALID_VERSION", "Expected version >= 1 is required", false);
        }

        ClosingBinderRecord current = getBinder(tenantId, actorId, id, correlationId);
        if (current.version() != request.version()) {
            throw new R63BinderException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Closing binder version mismatch: expected "
                            + request.version()
                            + " but current is "
                            + current.version(),
                    false);
        }

        String nextTitle =
                request.binderTitle() == null
                        ? current.binderTitle()
                        : validateBinderTitle(request.binderTitle());
        BinderMode nextMode =
                request.binderMode() == null
                        ? current.binderMode()
                        : parseBinderMode(request.binderMode());
        int nextDocumentCount =
                request.documentCount() == null
                        ? current.documentCount()
                        : validateDocumentCount(request.documentCount());
        boolean nextIncludeBates =
                request.includeBatesIndex() == null
                        ? current.includeBatesIndex()
                        : request.includeBatesIndex();
        boolean nextIncludeCoverTabs =
                request.includeCoverTabs() == null
                        ? current.includeCoverTabs()
                        : request.includeCoverTabs();
        BinderStatus nextStatus =
                request.status() == null ? current.status() : parseStatus(request.status());

        int nextVersion = current.version() + 1;
        Instant now = Instant.now(clock);
        String nextPayloadSha =
                sha256Hex(
                        canonicalCreatePayload(
                                nextTitle,
                                nextMode,
                                nextDocumentCount,
                                nextIncludeBates,
                                nextIncludeCoverTabs));
        String nextHmac =
                computeManifestHmac(
                        tenantId,
                        current.id(),
                        nextTitle,
                        nextMode,
                        nextDocumentCount,
                        nextIncludeBates,
                        nextIncludeCoverTabs,
                        nextStatus,
                        nextVersion);

        ClosingBinderRecord updated =
                new ClosingBinderRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        nextTitle,
                        nextMode,
                        nextDocumentCount,
                        nextIncludeBates,
                        nextIncludeCoverTabs,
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
                                    repository.updateBinderOptimistic(updated, request.version());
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
                                                updated.documentCount(),
                                                200,
                                                "stirling.r63.closing_binder.updated.v1",
                                                correlationId,
                                                now));
                            }
                            return applied;
                        });
        if (!ok) {
            throw new R63BinderException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Closing binder was modified concurrently; retry with latest version",
                    false);
        }

        publishEvent(
                tenantId,
                "stirling.r63.closing_binder.updated.v1",
                correlationId,
                Map.of(
                        "binderId", updated.id(),
                        "binderTitle", updated.binderTitle(),
                        "binderMode", updated.binderMode().name(),
                        "documentCount", updated.documentCount(),
                        "status", updated.status().name(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteBinder(String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R63BinderException(400, "INVALID_ID", "Closing binder ID is required", false);
        }
        boolean deleted =
                executeWithCircuitBreaker(
                        tenantId, () -> repository.deleteBinder(tenantId, id.trim()));
        if (!deleted) {
            throw new R63BinderException(
                    404, "BINDER_NOT_FOUND", "Closing binder not found: " + id, false);
        }
        publishEvent(
                tenantId,
                "stirling.r63.closing_binder.deleted.v1",
                correlationId,
                Map.of("binderId", id.trim(), "deletedBy", actorId));
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String binderId, int limit) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listUsage(tenantId, binderId, limit));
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
            throw new R63BinderException(
                    429,
                    "RATE_LIMITED",
                    "Too many closing binder requests for tenant; retry later",
                    true);
        }

        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null && clock.millis() < state.openUntilEpochMs.get()) {
            throw new R63BinderException(
                    503,
                    "CIRCUIT_OPEN",
                    "Closing binder backend circuit breaker is open; retry later",
                    true);
        }
    }

    private <T> T executeWithCircuitBreaker(String tenantId, CheckedSupplier<T> supplier) {
        try {
            T result = supplier.get();
            recordBackendSuccess(tenantId);
            return result;
        } catch (R63BinderException ex) {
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

    private String computeManifestHmac(
            String tenantId,
            String id,
            String binderTitle,
            BinderMode binderMode,
            int documentCount,
            boolean includeBatesIndex,
            boolean includeCoverTabs,
            BinderStatus status,
            int version) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        id,
                        binderTitle,
                        binderMode.name(),
                        Integer.toString(documentCount),
                        Boolean.toString(includeBatesIndex),
                        Boolean.toString(includeCoverTabs),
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
            String binderTitle,
            BinderMode binderMode,
            int documentCount,
            boolean includeBatesIndex,
            boolean includeCoverTabs) {
        return String.join(
                "|",
                binderTitle,
                binderMode.name(),
                Integer.toString(documentCount),
                Boolean.toString(includeBatesIndex),
                Boolean.toString(includeCoverTabs));
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw new R63BinderException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required", false);
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw new R63BinderException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters",
                    false);
        }
        return trimmed;
    }

    private static String validateBinderTitle(String binderTitle) {
        if (binderTitle == null || binderTitle.isBlank()) {
            throw new R63BinderException(
                    400, "INVALID_BINDER_TITLE", "binderTitle is required", false);
        }
        String trimmed = binderTitle.trim();
        if (trimmed.length() > 255) {
            throw new R63BinderException(
                    400,
                    "INVALID_BINDER_TITLE",
                    "binderTitle must be at most 255 characters",
                    false);
        }
        return trimmed;
    }

    private static int validateDocumentCount(Integer documentCount) {
        if (documentCount == null || documentCount < 1 || documentCount > 2000) {
            throw new R63BinderException(
                    400,
                    "INVALID_DOCUMENT_COUNT",
                    "documentCount must be between 1 and 2000 inclusive",
                    false);
        }
        return documentCount;
    }

    private static BinderMode parseBinderMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R63BinderException(
                    400, "INVALID_BINDER_MODE", "binderMode is required", false);
        }
        try {
            return BinderMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R63BinderException(
                    400, "INVALID_BINDER_MODE", "Unsupported binderMode: " + raw, false);
        }
    }

    private static BinderStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R63BinderException(400, "INVALID_STATUS", "status is required", false);
        }
        try {
            return BinderStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R63BinderException(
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
