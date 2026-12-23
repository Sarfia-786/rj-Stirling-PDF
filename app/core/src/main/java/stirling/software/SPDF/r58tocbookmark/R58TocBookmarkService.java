package stirling.software.SPDF.r58tocbookmark;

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

import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.BookmarkStatus;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.CloudEventEnvelope;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.CreateTocBookmarkRequest;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.R58TocBookmarkException;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.ServiceResult;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.TocBookmarkRecord;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.UpdateTocBookmarkRequest;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F58 (Header/Footer, TOC & Auto-Bookmark). Enforces validation,
 * idempotency replay/conflict checks, SHA-256 payload hashing, HMAC-SHA256 template integrity
 * sealing, optimistic locking, per-tenant token-bucket rate limiting, circuit breaking, and SSE
 * CloudEvents.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R58TocBookmarkService {

    private static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/header-footer-toc-auto-bookmark";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_DURATION_MS = 30_000L;

    private final R58TocBookmarkRepository repository;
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
    public R58TocBookmarkService(
            R58TocBookmarkRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r58.tocbookmark.hmac-secret:${stirling.documents.hmac-secret}}")
                    String hmacSecretValue,
            @Value("${stirling.r58.tocbookmark.rate-limit.capacity:60.0}") double maxTokens,
            @Value("${stirling.r58.tocbookmark.rate-limit.refill-per-sec:10.0}")
                    double refillTokensPerSecond) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                hmacSecretValue.getBytes(StandardCharsets.UTF_8),
                maxTokens,
                refillTokensPerSecond);
    }

    public R58TocBookmarkService(
            R58TocBookmarkRepository repository,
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

    public ServiceResult<TocBookmarkRecord> createBookmark(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateTocBookmarkRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R58TocBookmarkException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String templateName = validateTemplateName(request.templateName());
        String headerPattern = validatePattern(request.headerPattern(), "headerPattern");
        String footerPattern = validatePattern(request.footerPattern(), "footerPattern");
        int tocDepth = validateTocDepth(request.tocDepth());
        boolean autoDetectHeadings =
                request.autoDetectHeadings() == null || request.autoDetectHeadings();

        String canonicalPayload =
                canonicalCreatePayload(
                        templateName, headerPattern, footerPattern, tocDepth, autoDetectHeadings);
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<TocBookmarkRecord> existing =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> repository.findBookmarkByIdempotencyKey(tenantId, idempotencyKey));
        if (existing.isPresent()) {
            TocBookmarkRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new R58TocBookmarkException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload",
                        false);
            }
            return new ServiceResult<>(200, prev, true);
        }

        Instant now = Instant.now(clock);
        String id = "tb_" + UUID.randomUUID().toString().replace("-", "");
        BookmarkStatus initialStatus = BookmarkStatus.DRAFT;
        String bookmarkHmac =
                computeBookmarkHmac(
                        tenantId,
                        id,
                        templateName,
                        headerPattern,
                        footerPattern,
                        tocDepth,
                        autoDetectHeadings,
                        initialStatus,
                        1);

        TocBookmarkRecord record =
                new TocBookmarkRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        templateName,
                        headerPattern,
                        footerPattern,
                        tocDepth,
                        autoDetectHeadings,
                        bookmarkHmac,
                        initialStatus,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        TocBookmarkRecord saved =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            TocBookmarkRecord inserted = repository.insertBookmark(record);
                            repository.insertUsage(
                                    new UsageLedgerRecord(
                                            "use_" + UUID.randomUUID().toString().replace("-", ""),
                                            tenantId,
                                            inserted.id(),
                                            "CREATE",
                                            actorId,
                                            idempotencyKey,
                                            inserted.tocDepth(),
                                            201,
                                            "stirling.r58.tocbookmark.created.v1",
                                            correlationId,
                                            now));
                            return inserted;
                        });

        publishEvent(
                tenantId,
                "stirling.r58.tocbookmark.created.v1",
                correlationId,
                Map.of(
                        "bookmarkId", saved.id(),
                        "templateName", saved.templateName(),
                        "tocDepth", saved.tocDepth(),
                        "autoDetectHeadings", saved.autoDetectHeadings(),
                        "status", saved.status().name(),
                        "version", saved.version()));
        return new ServiceResult<>(201, saved, false);
    }

    public List<TocBookmarkRecord> listBookmarks(String tenantId, int limit, int offset) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listBookmarks(tenantId, limit, offset));
    }

    public TocBookmarkRecord getBookmark(
            String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R58TocBookmarkException(400, "INVALID_ID", "Bookmark ID is required", false);
        }
        return executeWithCircuitBreaker(
                tenantId,
                () ->
                        repository
                                .findBookmarkById(tenantId, id.trim())
                                .orElseThrow(
                                        () ->
                                                new R58TocBookmarkException(
                                                        404,
                                                        "BOOKMARK_NOT_FOUND",
                                                        "TOC bookmark template not found: " + id,
                                                        false)));
    }

    public TocBookmarkRecord updateBookmark(
            String tenantId,
            String actorId,
            String id,
            UpdateTocBookmarkRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R58TocBookmarkException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }
        if (request.version() == null || request.version() < 1) {
            throw new R58TocBookmarkException(
                    400, "INVALID_VERSION", "Expected version >= 1 is required", false);
        }

        TocBookmarkRecord current = getBookmark(tenantId, actorId, id, correlationId);
        if (current.version() != request.version()) {
            throw new R58TocBookmarkException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Bookmark version mismatch: expected "
                            + request.version()
                            + " but current is "
                            + current.version(),
                    false);
        }

        String nextTemplateName =
                request.templateName() == null
                        ? current.templateName()
                        : validateTemplateName(request.templateName());
        String nextHeaderPattern =
                request.headerPattern() == null
                        ? current.headerPattern()
                        : validatePattern(request.headerPattern(), "headerPattern");
        String nextFooterPattern =
                request.footerPattern() == null
                        ? current.footerPattern()
                        : validatePattern(request.footerPattern(), "footerPattern");
        int nextTocDepth =
                request.tocDepth() == null
                        ? current.tocDepth()
                        : validateTocDepth(request.tocDepth());
        boolean nextAutoDetect =
                request.autoDetectHeadings() == null
                        ? current.autoDetectHeadings()
                        : request.autoDetectHeadings();
        BookmarkStatus nextStatus =
                request.status() == null ? current.status() : parseStatus(request.status());

        int nextVersion = current.version() + 1;
        Instant now = Instant.now(clock);
        String nextPayloadSha =
                sha256Hex(
                        canonicalCreatePayload(
                                nextTemplateName,
                                nextHeaderPattern,
                                nextFooterPattern,
                                nextTocDepth,
                                nextAutoDetect));
        String nextHmac =
                computeBookmarkHmac(
                        tenantId,
                        current.id(),
                        nextTemplateName,
                        nextHeaderPattern,
                        nextFooterPattern,
                        nextTocDepth,
                        nextAutoDetect,
                        nextStatus,
                        nextVersion);

        TocBookmarkRecord updated =
                new TocBookmarkRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        nextTemplateName,
                        nextHeaderPattern,
                        nextFooterPattern,
                        nextTocDepth,
                        nextAutoDetect,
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
                                    repository.updateBookmarkOptimistic(updated, request.version());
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
                                                updated.tocDepth(),
                                                200,
                                                "stirling.r58.tocbookmark.updated.v1",
                                                correlationId,
                                                now));
                            }
                            return applied;
                        });
        if (!ok) {
            throw new R58TocBookmarkException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Bookmark was modified concurrently; retry with latest version",
                    false);
        }

        publishEvent(
                tenantId,
                "stirling.r58.tocbookmark.updated.v1",
                correlationId,
                Map.of(
                        "bookmarkId", updated.id(),
                        "templateName", updated.templateName(),
                        "tocDepth", updated.tocDepth(),
                        "autoDetectHeadings", updated.autoDetectHeadings(),
                        "status", updated.status().name(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteBookmark(String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R58TocBookmarkException(400, "INVALID_ID", "Bookmark ID is required", false);
        }
        boolean deleted =
                executeWithCircuitBreaker(
                        tenantId, () -> repository.deleteBookmark(tenantId, id.trim()));
        if (!deleted) {
            throw new R58TocBookmarkException(
                    404, "BOOKMARK_NOT_FOUND", "TOC bookmark template not found: " + id, false);
        }
        publishEvent(
                tenantId,
                "stirling.r58.tocbookmark.deleted.v1",
                correlationId,
                Map.of("bookmarkId", id.trim(), "deletedBy", actorId));
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String bookmarkId, int limit) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listUsage(tenantId, bookmarkId, limit));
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
            throw new R58TocBookmarkException(
                    429,
                    "RATE_LIMITED",
                    "Too many TOC bookmark requests for tenant; retry later",
                    true);
        }

        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null && clock.millis() < state.openUntilEpochMs.get()) {
            throw new R58TocBookmarkException(
                    503,
                    "CIRCUIT_OPEN",
                    "TOC bookmark backend circuit breaker is open; retry later",
                    true);
        }
    }

    private <T> T executeWithCircuitBreaker(String tenantId, CheckedSupplier<T> supplier) {
        try {
            T result = supplier.get();
            recordBackendSuccess(tenantId);
            return result;
        } catch (R58TocBookmarkException ex) {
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

    private String computeBookmarkHmac(
            String tenantId,
            String id,
            String templateName,
            String headerPattern,
            String footerPattern,
            int tocDepth,
            boolean autoDetectHeadings,
            BookmarkStatus status,
            int version) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        id,
                        templateName,
                        headerPattern,
                        footerPattern,
                        Integer.toString(tocDepth),
                        Boolean.toString(autoDetectHeadings),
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
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String canonicalCreatePayload(
            String templateName,
            String headerPattern,
            String footerPattern,
            int tocDepth,
            boolean autoDetectHeadings) {
        return String.join(
                "|",
                templateName,
                headerPattern,
                footerPattern,
                Integer.toString(tocDepth),
                Boolean.toString(autoDetectHeadings));
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw new R58TocBookmarkException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required", false);
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw new R58TocBookmarkException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters",
                    false);
        }
        return trimmed;
    }

    private static String validateTemplateName(String templateName) {
        if (templateName == null || templateName.isBlank()) {
            throw new R58TocBookmarkException(
                    400, "INVALID_TEMPLATE_NAME", "templateName is required", false);
        }
        String trimmed = templateName.trim();
        if (trimmed.length() > 255) {
            throw new R58TocBookmarkException(
                    400,
                    "INVALID_TEMPLATE_NAME",
                    "templateName must be at most 255 characters",
                    false);
        }
        return trimmed;
    }

    private static String validatePattern(String pattern, String fieldName) {
        if (pattern == null || pattern.isBlank()) {
            throw new R58TocBookmarkException(
                    400, "INVALID_PATTERN", fieldName + " is required", false);
        }
        String trimmed = pattern.trim();
        if (trimmed.length() > 512) {
            throw new R58TocBookmarkException(
                    400, "INVALID_PATTERN", fieldName + " must be at most 512 characters", false);
        }
        return trimmed;
    }

    private static int validateTocDepth(Integer tocDepth) {
        if (tocDepth == null || tocDepth < 1 || tocDepth > 6) {
            throw new R58TocBookmarkException(
                    400, "INVALID_TOC_DEPTH", "tocDepth must be between 1 and 6 inclusive", false);
        }
        return tocDepth;
    }

    private static BookmarkStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R58TocBookmarkException(400, "INVALID_STATUS", "status is required", false);
        }
        try {
            return BookmarkStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R58TocBookmarkException(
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
