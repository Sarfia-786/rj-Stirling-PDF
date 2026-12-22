package stirling.software.SPDF.r03cloudevents;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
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
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.CircuitBreakerState;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DeliveryAttemptRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DispatchOutcome;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DispatchUpdateRequest;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.EnqueueOutcome;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.EnqueueRequest;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.OutboxEventRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.OutboxSummary;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service implementing CloudEvents 1.0 durable outbox, SHA-256 + HMAC-SHA256 signing &
 * constant-time verification, per-tenant sliding-window circuit breaking, exponential backoff with
 * deterministic jitter, per-tenant adaptive token-bucket rate limiting, SSE fan-out, and immutable
 * usage ledger tracking.
 */
@Service
public class R03CloudEventsService {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_WINDOW_SECONDS = 30L;
    private static final long CIRCUIT_OPEN_SECONDS = 30L;
    private static final long MAX_BACKOFF_MS = 300_000L;
    private static final long SSE_TIMEOUT_MS = 300_000L;

    private static final Set<String> VALID_DISPATCH_STATUSES =
            Set.of(
                    R03CloudEventsModels.STATUS_PENDING,
                    R03CloudEventsModels.STATUS_RETRYING,
                    R03CloudEventsModels.STATUS_DELIVERED,
                    R03CloudEventsModels.STATUS_DEAD_LETTERED);

    private final R03CloudEventsRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacSecret;
    private final Clock clock;
    private final int rateLimitCapacity;
    private final double rateLimitRefillPerSec;

    private final ConcurrentHashMap<String, SlidingCircuitWindow> circuits =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TenantTokenBucket> rateBuckets =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    public static final class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }
    }

    public static final class ConflictException extends RuntimeException {
        private final String errorCode;

        public ConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public static final class RateLimitExceededException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitExceededException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private static final class SlidingCircuitWindow {
        private final String tenantId;
        private final String targetKey;
        private final Deque<Instant> failures = new ArrayDeque<>();
        private Instant openedUntil = Instant.EPOCH;

        private SlidingCircuitWindow(String tenantId, String targetKey) {
            this.tenantId = tenantId;
            this.targetKey = targetKey;
        }

        private synchronized void prune(Instant now) {
            Instant cutoff = now.minusSeconds(CIRCUIT_WINDOW_SECONDS);
            while (!failures.isEmpty() && failures.peekFirst().isBefore(cutoff)) {
                failures.pollFirst();
            }
        }

        private synchronized CircuitBreakerState recordFailure(Instant now) {
            prune(now);
            failures.addLast(now);
            if (failures.size() >= CIRCUIT_FAILURE_THRESHOLD) {
                openedUntil = now.plusSeconds(CIRCUIT_OPEN_SECONDS);
            }
            return snapshot(now);
        }

        private synchronized CircuitBreakerState recordSuccess(Instant now) {
            failures.clear();
            openedUntil = Instant.EPOCH;
            return snapshot(now);
        }

        private synchronized CircuitBreakerState snapshot(Instant now) {
            prune(now);
            boolean open = now.isBefore(openedUntil);
            String state = open ? "OPEN" : "CLOSED";
            return new CircuitBreakerState(
                    tenantId, targetKey, state, failures.size(), open ? openedUntil : null, open);
        }
    }

    private static final class TenantTokenBucket {
        private final double capacity;
        private final double refillPerSec;
        private double tokens;
        private Instant lastRefill;

        private TenantTokenBucket(double capacity, double refillPerSec, Instant now) {
            this.capacity = Math.max(1.0, capacity);
            this.refillPerSec = Math.max(0.0, refillPerSec);
            this.tokens = this.capacity;
            this.lastRefill = now;
        }

        private synchronized boolean tryConsume(Instant now) {
            if (now.isAfter(lastRefill) && refillPerSec > 0.0) {
                double elapsedSec = (now.toEpochMilli() - lastRefill.toEpochMilli()) / 1000.0;
                if (elapsedSec > 0.0) {
                    tokens = Math.min(capacity, tokens + elapsedSec * refillPerSec);
                    lastRefill = now;
                }
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        private synchronized long retryAfterSeconds() {
            if (refillPerSec <= 0.0) {
                return 60L;
            }
            double needed = Math.max(0.0, 1.0 - tokens);
            return Math.max(1L, (long) Math.ceil(needed / refillPerSec));
        }
    }

    @Autowired
    public R03CloudEventsService(
            R03CloudEventsRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.cloudevents.hmac-secret:}") String configuredHmacSecret,
            @Value("${stirling.platform.cloudevents.rate-limit-capacity:60}") int rateLimitCapacity,
            @Value("${stirling.platform.cloudevents.rate-limit-refill-per-sec:10.0}")
                    double rateLimitRefillPerSec) {
        this(
                repository,
                objectMapper,
                resolveSecretBytes(configuredHmacSecret),
                Clock.systemUTC(),
                rateLimitCapacity,
                rateLimitRefillPerSec);
    }

    public R03CloudEventsService(
            R03CloudEventsRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacSecret,
            Clock clock,
            int rateLimitCapacity,
            double rateLimitRefillPerSec) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacSecret == null || hmacSecret.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 secret must be at least 32 bytes");
        }
        this.hmacSecret = hmacSecret.clone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1, rateLimitCapacity);
        this.rateLimitRefillPerSec = Math.max(0.0, rateLimitRefillPerSec);
    }

    public EnqueueOutcome enqueue(
            PlatformAuthPrincipal principal, EnqueueRequest request, String headerIdempotencyKey) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (request == null) {
            throw new ValidationException("Request body must not be null");
        }
        String targetUrl = validateTargetUrl(request.targetUrl());
        String eventType =
                (request.eventType() == null || request.eventType().isBlank())
                        ? R03CloudEventsModels.DEFAULT_EVENT_TYPE
                        : request.eventType().trim();
        String source =
                (request.source() == null || request.source().isBlank())
                        ? R03CloudEventsModels.DEFAULT_SOURCE
                        : request.source().trim();
        String subject =
                (request.subject() == null || request.subject().isBlank())
                        ? "workflow-event"
                        : request.subject().trim();
        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        Map<String, Object> payload = request.payload() == null ? Map.of() : request.payload();
        String payloadJson = serializePayload(payload);
        String payloadSha256 = sha256Hex(payloadJson);

        Instant now = clock.instant();
        String eventId = "ce_" + UUID.randomUUID().toString().replace("-", "");
        String signature =
                computeEnvelopeSignature(
                        R03CloudEventsModels.CLOUDEVENTS_SPEC_VERSION,
                        eventType,
                        source,
                        subject,
                        eventId,
                        payloadSha256);

        CircuitBreakerState circuit = getCircuitState(tenantId, targetUrl);
        boolean degradedMode = circuit.degradedMode();
        String initialStatus =
                degradedMode
                        ? R03CloudEventsModels.STATUS_RETRYING
                        : R03CloudEventsModels.STATUS_PENDING;
        Instant nextRetryAt = degradedMode ? circuit.openedUntil() : null;

        OutboxEventRecord candidate =
                new OutboxEventRecord(
                        eventId,
                        tenantId,
                        idempotencyKey,
                        R03CloudEventsModels.CLOUDEVENTS_SPEC_VERSION,
                        eventType,
                        source,
                        subject,
                        targetUrl,
                        R03CloudEventsModels.DATA_CONTENT_TYPE,
                        payloadJson,
                        payloadSha256,
                        signature,
                        initialStatus,
                        0,
                        nextRetryAt,
                        1L,
                        degradedMode,
                        principal.principalId(),
                        now,
                        now);

        EnqueueOutcome outcome;
        try {
            outcome = repository.saveIdempotent(candidate);
        } catch (IllegalStateException ex) {
            if (R03CloudEventsRepository.CODE_IDEMPOTENCY_CONFLICT.equals(ex.getMessage())) {
                recordUsage(
                        principal,
                        "ENQUEUE",
                        null,
                        409,
                        elapsedMs(startNanos),
                        payloadJson.getBytes(StandardCharsets.UTF_8).length,
                        degradedMode);
                throw new ConflictException(
                        R03CloudEventsRepository.CODE_IDEMPOTENCY_CONFLICT,
                        "Idempotency key already exists with a different payload");
            }
            throw ex;
        }

        int statusCode = outcome.idempotentReplay() ? 200 : 201;
        recordUsage(
                principal,
                outcome.idempotentReplay() ? "ENQUEUE_REPLAY" : "ENQUEUE",
                outcome.event().id(),
                statusCode,
                elapsedMs(startNanos),
                payloadJson.getBytes(StandardCharsets.UTF_8).length,
                outcome.event().degradedMode());

        if (!outcome.idempotentReplay()) {
            broadcastToTenant(
                    tenantId, "cloudevent.enqueued", toCloudEventEnvelope(outcome.event()));
        }
        return outcome;
    }

    public OutboxEventRecord getById(PlatformAuthPrincipal principal, String eventId) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        OutboxEventRecord event =
                repository
                        .findById(tenantId, eventId)
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "CloudEvents outbox record not found: " + eventId));
        recordUsage(
                principal,
                "GET",
                event.id(),
                200,
                elapsedMs(startNanos),
                event.payloadJson().getBytes(StandardCharsets.UTF_8).length,
                event.degradedMode());
        return event;
    }

    public List<DeliveryAttemptRecord> listDeliveries(
            PlatformAuthPrincipal principal, String eventId) {
        return repository.listDeliveries(principal.tenantId(), eventId);
    }

    public List<OutboxEventRecord> listByTenant(PlatformAuthPrincipal principal) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        List<OutboxEventRecord> events = repository.listByTenant(tenantId);
        recordUsage(
                principal,
                "LIST",
                null,
                200,
                elapsedMs(startNanos),
                0,
                !listOpenCircuits(tenantId).isEmpty());
        return events;
    }

    public OutboxSummary summarizeTenant(String tenantId, List<OutboxEventRecord> events) {
        int pending = 0;
        int retrying = 0;
        int delivered = 0;
        int deadLettered = 0;
        int degraded = 0;
        for (OutboxEventRecord e : events) {
            if (e.degradedMode()) {
                degraded++;
            }
            switch (e.status()) {
                case R03CloudEventsModels.STATUS_PENDING -> pending++;
                case R03CloudEventsModels.STATUS_RETRYING -> retrying++;
                case R03CloudEventsModels.STATUS_DELIVERED -> delivered++;
                case R03CloudEventsModels.STATUS_DEAD_LETTERED -> deadLettered++;
                default -> {}
            }
        }
        return new OutboxSummary(
                tenantId,
                events.size(),
                pending,
                retrying,
                delivered,
                deadLettered,
                degraded,
                listOpenCircuits(tenantId));
    }

    public DispatchOutcome recordDeliveryOutcome(
            PlatformAuthPrincipal principal, String eventId, DispatchUpdateRequest request) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (request == null
                || request.expectedVersion() == null
                || request.expectedVersion() < 1L) {
            throw new ValidationException(
                    "expectedVersion (>= 1) is required for optimistic locking");
        }
        String normalizedStatus =
                request.status() == null ? "" : request.status().trim().toUpperCase(Locale.ROOT);
        if (!VALID_DISPATCH_STATUSES.contains(normalizedStatus)) {
            throw new ValidationException(
                    "Invalid status; expected one of " + VALID_DISPATCH_STATUSES);
        }

        OutboxEventRecord current =
                repository
                        .findById(tenantId, eventId)
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "CloudEvents outbox record not found: " + eventId));

        Instant now = clock.instant();
        int nextAttempt = current.attemptCount() + 1;
        boolean failed =
                R03CloudEventsModels.STATUS_RETRYING.equals(normalizedStatus)
                        || R03CloudEventsModels.STATUS_DEAD_LETTERED.equals(normalizedStatus)
                        || (request.httpStatus() != null && request.httpStatus() >= 400);

        String targetKey = normalizeTargetKey(current.targetUrl());
        SlidingCircuitWindow window =
                circuits.computeIfAbsent(
                        circuitMapKey(tenantId, targetKey),
                        k -> new SlidingCircuitWindow(tenantId, targetKey));

        CircuitBreakerState circuit;
        if (R03CloudEventsModels.STATUS_DELIVERED.equals(normalizedStatus)) {
            circuit = window.recordSuccess(now);
        } else if (failed) {
            circuit = window.recordFailure(now);
        } else {
            circuit = window.snapshot(now);
        }

        Instant nextRetryAt = null;
        if (R03CloudEventsModels.STATUS_RETRYING.equals(normalizedStatus)) {
            Instant backoffAt = computeNextRetryAt(current.id(), nextAttempt, now);
            nextRetryAt =
                    circuit.degradedMode()
                                    && circuit.openedUntil() != null
                                    && circuit.openedUntil().isAfter(backoffAt)
                            ? circuit.openedUntil()
                            : backoffAt;
        }

        long measuredLatency =
                request.latencyMs() != null && request.latencyMs() >= 0L
                        ? request.latencyMs()
                        : elapsedMs(startNanos);

        DeliveryAttemptRecord delivery =
                new DeliveryAttemptRecord(
                        "dlv_" + UUID.randomUUID().toString().replace("-", ""),
                        current.id(),
                        tenantId,
                        nextAttempt,
                        request.httpStatus(),
                        normalizedStatus,
                        measuredLatency,
                        request.errorMessage(),
                        principal.principalId(),
                        now);

        OutboxEventRecord updated;
        try {
            updated =
                    repository.updateWithOptimisticLock(
                            tenantId,
                            eventId,
                            request.expectedVersion(),
                            normalizedStatus,
                            nextAttempt,
                            nextRetryAt,
                            circuit.degradedMode(),
                            now,
                            delivery);
        } catch (NoSuchElementException ex) {
            throw new NotFoundException("CloudEvents outbox record not found: " + eventId);
        } catch (IllegalStateException ex) {
            if (R03CloudEventsRepository.CODE_VERSION_CONFLICT.equals(ex.getMessage())) {
                recordUsage(
                        principal,
                        "DISPATCH_UPDATE",
                        eventId,
                        409,
                        elapsedMs(startNanos),
                        0,
                        circuit.degradedMode());
                throw new ConflictException(
                        R03CloudEventsRepository.CODE_VERSION_CONFLICT,
                        "Stale expectedVersion for CloudEvents outbox record " + eventId);
            }
            throw ex;
        }

        recordUsage(
                principal,
                "DISPATCH_UPDATE",
                updated.id(),
                200,
                elapsedMs(startNanos),
                updated.payloadJson().getBytes(StandardCharsets.UTF_8).length,
                updated.degradedMode());

        broadcastToTenant(tenantId, "cloudevent.updated", toCloudEventEnvelope(updated));
        return new DispatchOutcome(updated, delivery, circuit);
    }

    public boolean verifyEnvelopeSignature(OutboxEventRecord event, String providedSignature) {
        if (event == null || event.payloadJson() == null) {
            return false;
        }
        String candidateSig =
                (providedSignature == null || providedSignature.isBlank())
                        ? event.hmacSignature()
                        : providedSignature.trim();
        if (candidateSig == null || candidateSig.isBlank()) {
            return false;
        }
        String recomputedPayloadSha = sha256Hex(event.payloadJson());
        if (!MessageDigest.isEqual(
                recomputedPayloadSha.getBytes(StandardCharsets.UTF_8),
                event.payloadSha256().getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        String expectedSig =
                computeEnvelopeSignature(
                        event.specVersion(),
                        event.eventType(),
                        event.source(),
                        event.subject(),
                        event.id(),
                        recomputedPayloadSha);
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                candidateSig.getBytes(StandardCharsets.UTF_8));
    }

    public boolean verifyEventById(
            PlatformAuthPrincipal principal, String eventId, String providedSignature) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        OutboxEventRecord event =
                repository
                        .findById(tenantId, eventId)
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "CloudEvents outbox record not found: " + eventId));
        boolean valid = verifyEnvelopeSignature(event, providedSignature);
        recordUsage(
                principal,
                "VERIFY",
                event.id(),
                200,
                elapsedMs(startNanos),
                0,
                event.degradedMode());
        return valid;
    }

    public void deleteEvent(PlatformAuthPrincipal principal, String eventId) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascading(tenantId, eventId);
        if (!deleted) {
            throw new NotFoundException("CloudEvents outbox record not found: " + eventId);
        }
        recordUsage(
                principal,
                "DELETE",
                eventId,
                200,
                elapsedMs(startNanos),
                0,
                !listOpenCircuits(tenantId).isEmpty());
    }

    public List<UsageLedgerRecord> listUsage(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        return repository.listUsageByTenant(tenantId);
    }

    public SseEmitter subscribeStream(PlatformAuthPrincipal principal) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            Map<String, Object> handshake = new LinkedHashMap<>();
            handshake.put("specversion", R03CloudEventsModels.CLOUDEVENTS_SPEC_VERSION);
            handshake.put("type", "com.signet.r43.r03_cloudevents_stream.connected.v1");
            handshake.put("tenantId", tenantId);
            handshake.put("time", clock.instant().toString());
            emitter.send(SseEmitter.event().name("connected").data(handshake));
        } catch (IOException ex) {
            list.remove(emitter);
            emitter.completeWithError(ex);
        }

        recordUsage(
                principal,
                "STREAM_SUBSCRIBE",
                null,
                200,
                elapsedMs(startNanos),
                0,
                !listOpenCircuits(tenantId).isEmpty());
        return emitter;
    }

    public CircuitBreakerState getCircuitState(String tenantId, String targetUrl) {
        String targetKey = normalizeTargetKey(targetUrl);
        SlidingCircuitWindow window = circuits.get(circuitMapKey(tenantId, targetKey));
        if (window == null) {
            return new CircuitBreakerState(tenantId, targetKey, "CLOSED", 0, null, false);
        }
        return window.snapshot(clock.instant());
    }

    public List<CircuitBreakerState> listOpenCircuits(String tenantId) {
        Instant now = clock.instant();
        List<CircuitBreakerState> open = new ArrayList<>();
        for (SlidingCircuitWindow window : circuits.values()) {
            if (tenantId.equals(window.tenantId)) {
                CircuitBreakerState snap = window.snapshot(now);
                if (snap.degradedMode()) {
                    open.add(snap);
                }
            }
        }
        return List.copyOf(open);
    }

    /** Constructs a CloudEvents 1.0 compliant JSON envelope map for REST/SSE delivery. */
    public Map<String, Object> toCloudEventEnvelope(OutboxEventRecord event) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", event.specVersion());
        envelope.put("type", event.eventType());
        envelope.put("id", event.id());
        envelope.put("source", event.source());
        envelope.put("subject", event.subject());
        envelope.put("time", event.createdAt().toString());
        envelope.put("datacontenttype", event.dataContentType());
        envelope.put("tenantid", event.tenantId());
        envelope.put("idempotencykey", event.idempotencyKey());
        envelope.put("targeturl", event.targetUrl());
        envelope.put("payloadsha256", event.payloadSha256());
        envelope.put("hmacsignature", event.hmacSignature());
        envelope.put("status", event.status());
        envelope.put("attemptcount", event.attemptCount());
        envelope.put(
                "nextretryat", event.nextRetryAt() == null ? null : event.nextRetryAt().toString());
        envelope.put("version", event.version());
        envelope.put("degradedmode", event.degradedMode());
        envelope.put("data", deserializePayload(event.payloadJson()));
        return envelope;
    }

    /**
     * Computes exponential backoff with deterministic SHA-256 jitter (cryptographic SHA-256
     * jitter).
     */
    public Instant computeNextRetryAt(String eventId, int attemptCount, Instant now) {
        int clampedAttempt = Math.max(1, Math.min(attemptCount, 8));
        long baseDelayMs = Math.min(MAX_BACKOFF_MS, 1_000L * (1L << (clampedAttempt - 1)));
        byte[] hash = sha256Bytes(eventId + ":" + attemptCount);
        int unsigned16 = ((hash[0] & 0xFF) << 8) | (hash[1] & 0xFF);
        long jitterBound = Math.max(1L, baseDelayMs / 4L);
        long jitterMs = unsigned16 % jitterBound;
        return now.plusMillis(Math.min(MAX_BACKOFF_MS, baseDelayMs + jitterMs));
    }

    public static String sha256Hex(String value) {
        byte[] digest = sha256Bytes(value == null ? "" : value);
        return toHex(digest);
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        TenantTokenBucket bucket =
                rateBuckets.computeIfAbsent(
                        tenantId,
                        k -> new TenantTokenBucket(rateLimitCapacity, rateLimitRefillPerSec, now));
        if (!bucket.tryConsume(now)) {
            throw new RateLimitExceededException(
                    "Tenant rate limit exceeded for CloudEvents bridge",
                    bucket.retryAfterSeconds());
        }
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String operation,
            String outboxId,
            int statusCode,
            long latencyMs,
            int payloadBytes,
            boolean degradedMode) {
        UsageLedgerRecord rec =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        principal.principalId(),
                        operation,
                        outboxId,
                        statusCode,
                        latencyMs,
                        payloadBytes,
                        degradedMode,
                        principal.correlationId(),
                        clock.instant());
        repository.appendUsage(rec);
    }

    private void broadcastToTenant(
            String tenantId, String eventName, Map<String, Object> envelope) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(envelope));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private String computeEnvelopeSignature(
            String specVersion,
            String eventType,
            String source,
            String subject,
            String id,
            String payloadSha256) {
        String canonical =
                specVersion
                        + "\n"
                        + eventType
                        + "\n"
                        + source
                        + "\n"
                        + (subject == null ? "" : subject)
                        + "\n"
                        + id
                        + "\n"
                        + payloadSha256;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacSecret, HMAC_ALG));
            return toHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private String serializePayload(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new ValidationException("Unable to serialize event payload to JSON");
        }
    }

    private Object deserializePayload(String payloadJson) {
        try {
            return objectMapper.readValue(payloadJson, Object.class);
        } catch (JacksonException ex) {
            return payloadJson;
        }
    }

    private static String validateTargetUrl(String targetUrl) {
        if (targetUrl == null || targetUrl.isBlank()) {
            throw new ValidationException("targetUrl is required");
        }
        String trimmed = targetUrl.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null
                    || (!scheme.equalsIgnoreCase("https") && !scheme.equalsIgnoreCase("http"))
                    || uri.getHost() == null
                    || uri.getHost().isBlank()) {
                throw new ValidationException("targetUrl must be a valid http or https URL");
            }
            return trimmed;
        } catch (IllegalArgumentException ex) {
            throw new ValidationException("targetUrl is malformed");
        }
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate =
                (headerKey != null && !headerKey.isBlank())
                        ? headerKey.trim()
                        : (bodyKey != null && !bodyKey.isBlank() ? bodyKey.trim() : null);
        if (candidate == null) {
            return "idem_" + UUID.randomUUID().toString().replace("-", "");
        }
        if (candidate.length() > 128) {
            throw new ValidationException("idempotencyKey must be at most 128 characters");
        }
        return candidate;
    }

    private static String normalizeTargetKey(String targetUrl) {
        try {
            URI uri = URI.create(targetUrl);
            String host =
                    uri.getHost() == null ? targetUrl : uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            return port > 0 ? host + ":" + port : host;
        } catch (IllegalArgumentException ex) {
            return targetUrl.toLowerCase(Locale.ROOT);
        }
    }

    private static String circuitMapKey(String tenantId, String targetKey) {
        return tenantId + "::" + targetKey;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static byte[] sha256Bytes(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] resolveSecretBytes(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            return sha256Bytes(configuredSecret);
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }
}
