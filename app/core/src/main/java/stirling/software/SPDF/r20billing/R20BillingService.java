package stirling.software.SPDF.r20billing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
import stirling.software.SPDF.r20billing.R20BillingModels.BillingEntitlementRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.CreateEntitlementOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.CreateEntitlementRequest;
import stirling.software.SPDF.r20billing.R20BillingModels.MeterEventRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.MeterUsageOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.RecordMeterUsageRequest;
import stirling.software.SPDF.r20billing.R20BillingModels.UsageLedgerRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.WebhookVerificationOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.WebhookVerifyRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core service for R43-F20 Stripe/Usage Metering &amp; Self-Serve Billing.
 *
 * <p>Implements windowed usage aggregation, hard-cap and soft-cap overage enforcement, real
 * Stripe-compatible HMAC-SHA256 webhook verification with constant-time digest comparison,
 * per-tenant sliding-window circuit breaking, adaptive token-bucket rate limiting, CloudEvents 1.0
 * ledger emission, and tenant-scoped SSE streaming.
 */
@Service
public class R20BillingService {

    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.stripe_usage_metering_self_serve_billing.v1";
    public static final String CLOUD_EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/stripe-usage-metering-self-serve-billing";
    public static final Set<String> ALLOWED_PLAN_TIERS = Set.of("FREE", "PRO", "ENTERPRISE");
    public static final Set<String> ALLOWED_BILLING_PERIODS = Set.of("MONTHLY", "ANNUAL", "CUSTOM");

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final long DEFAULT_WEBHOOK_TOLERANCE_SECONDS = 300L;
    private static final int CIRCUIT_BREAKER_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_BREAKER_WINDOW = Duration.ofSeconds(30);
    private static final Duration CIRCUIT_BREAKER_OPEN_DURATION = Duration.ofSeconds(30);
    private static final int DEFAULT_RATE_LIMIT_CAPACITY = 60;
    private static final double DEFAULT_RATE_LIMIT_REFILL_PER_SECOND = 20.0;
    private static final DateTimeFormatter WINDOW_BUCKET_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH").withZone(ZoneOffset.UTC);

    public static class RateLimitExceededException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitExceededException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    public static class CircuitBreakerOpenException extends RuntimeException {
        private final long retryAfterSeconds;

        public CircuitBreakerOpenException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private static final class TenantCircuitBreaker {
        private final Deque<Instant> recentFailures = new ArrayDeque<>();
        private Instant openUntil = Instant.EPOCH;

        synchronized void checkAllowed(Instant now) {
            if (now.isBefore(openUntil)) {
                long remaining = Math.max(1L, Duration.between(now, openUntil).toSeconds());
                throw new CircuitBreakerOpenException(
                        "CIRCUIT_BREAKER_OPEN: billing circuit breaker open for tenant", remaining);
            }
        }

        synchronized void recordFailure(Instant now) {
            Instant cutoff = now.minus(CIRCUIT_BREAKER_WINDOW);
            while (!recentFailures.isEmpty() && recentFailures.peekFirst().isBefore(cutoff)) {
                recentFailures.pollFirst();
            }
            recentFailures.addLast(now);
            if (recentFailures.size() >= CIRCUIT_BREAKER_FAILURE_THRESHOLD) {
                openUntil = now.plus(CIRCUIT_BREAKER_OPEN_DURATION);
                recentFailures.clear();
            }
        }
    }

    private static final class AdaptiveTokenBucket {
        private final double baseCapacity;
        private final double baseRefillPerSecond;
        private double effectiveCapacity;
        private double tokens;
        private Instant lastRefill;
        private int consecutiveThrottles;

        AdaptiveTokenBucket(double capacity, double refillPerSecond, Instant now) {
            this.baseCapacity = Math.max(1.0, capacity);
            this.baseRefillPerSecond = Math.max(0.0, refillPerSecond);
            this.effectiveCapacity = this.baseCapacity;
            this.tokens = this.baseCapacity;
            this.lastRefill = now;
        }

        synchronized void consumeOrThrow(Instant now) {
            double elapsedSeconds =
                    Math.max(0.0, Duration.between(lastRefill, now).toNanos() / 1_000_000_000.0);
            if (elapsedSeconds > 0.0 && baseRefillPerSecond > 0.0) {
                double replenished = elapsedSeconds * baseRefillPerSecond;
                tokens = Math.min(effectiveCapacity, tokens + replenished);
                lastRefill = now;
                if (tokens >= effectiveCapacity && effectiveCapacity < baseCapacity) {
                    effectiveCapacity = Math.min(baseCapacity, effectiveCapacity + 1.0);
                    consecutiveThrottles = 0;
                }
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return;
            }
            consecutiveThrottles++;
            if (consecutiveThrottles >= 3) {
                effectiveCapacity = Math.max(1.0, effectiveCapacity * 0.75);
            }
            long retryAfter =
                    baseRefillPerSecond > 0.0
                            ? Math.max(1L, (long) Math.ceil((1.0 - tokens) / baseRefillPerSecond))
                            : 1L;
            throw new RateLimitExceededException(
                    "RATE_LIMIT_EXCEEDED: per-tenant billing rate limit exceeded", retryAfter);
        }
    }

    private final R20BillingRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] webhookSigningSecret;
    private final Clock clock;
    private final int rateLimitCapacity;
    private final double rateLimitRefillPerSecond;
    private final ConcurrentHashMap<String, TenantCircuitBreaker> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AdaptiveTokenBucket> rateLimiters =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R20BillingService(
            R20BillingRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.billing.stripe-webhook-secret:}")
                    String configuredWebhookSecret) {
        this(
                repository,
                objectMapper,
                configuredWebhookSecret,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_CAPACITY,
                DEFAULT_RATE_LIMIT_REFILL_PER_SECOND);
    }

    public R20BillingService(
            R20BillingRepository repository,
            ObjectMapper objectMapper,
            String configuredWebhookSecret,
            Clock clock,
            int rateLimitCapacity,
            double rateLimitRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.webhookSigningSecret = resolveWebhookSecret(configuredWebhookSecret);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1, rateLimitCapacity);
        this.rateLimitRefillPerSecond = Math.max(0.0, rateLimitRefillPerSecond);
    }

    public CreateEntitlementOutcome createEntitlement(
            PlatformAuthPrincipal principal,
            CreateEntitlementRequest request,
            String headerIdempotencyKey) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }

        String planTier = normalizePlanTier(request.planTier());
        String billingPeriod = normalizeBillingPeriod(request.billingPeriod());
        long monthlyQuota =
                request.monthlyQuotaUnits() != null
                        ? request.monthlyQuotaUnits()
                        : defaultQuotaForTier(planTier);
        if (monthlyQuota <= 0L) {
            throw new IllegalArgumentException("monthlyQuotaUnits must be greater than zero");
        }
        boolean hardCapEnabled = request.hardCapEnabled() != null ? request.hardCapEnabled() : true;
        String stripeCustomerRef =
                request.stripeCustomerRef() == null || request.stripeCustomerRef().isBlank()
                        ? null
                        : request.stripeCustomerRef().trim();
        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String payloadSha256 =
                computeEntitlementPayloadSha256(
                        planTier, billingPeriod, monthlyQuota, hardCapEnabled, stripeCustomerRef);

        Instant now = clock.instant();
        BillingEntitlementRecord candidate =
                new BillingEntitlementRecord(
                        "ent_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        idempotencyKey,
                        planTier,
                        billingPeriod,
                        monthlyQuota,
                        0L,
                        0L,
                        hardCapEnabled,
                        "ACTIVE",
                        stripeCustomerRef,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        CreateEntitlementOutcome outcome = repository.createEntitlement(candidate);
        if (!outcome.replayed()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("entitlementId", outcome.record().id());
            data.put("planTier", outcome.record().planTier());
            data.put("billingPeriod", outcome.record().billingPeriod());
            data.put("monthlyQuotaUnits", outcome.record().monthlyQuotaUnits());
            data.put("hardCapEnabled", outcome.record().hardCapEnabled());
            data.put("entitlementStatus", outcome.record().entitlementStatus());
            emitLedgerAndBroadcast(
                    principal, outcome.record().id(), "ENTITLEMENT_CREATED", 0L, data, now);
        }
        return outcome;
    }

    public List<BillingEntitlementRecord> listEntitlements(PlatformAuthPrincipal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        return repository.listEntitlements(principal.tenantId());
    }

    public Map<String, Object> getEntitlementDetails(
            PlatformAuthPrincipal principal, String entitlementId) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        validateNonBlank(entitlementId, "entitlementId");

        BillingEntitlementRecord entitlement =
                repository
                        .findEntitlement(principal.tenantId(), entitlementId.trim())
                        .orElseThrow(
                                () ->
                                        new NoSuchElementException(
                                                "ENTITLEMENT_NOT_FOUND: " + entitlementId));
        List<MeterEventRecord> meterEvents =
                repository.listMeterEvents(principal.tenantId(), entitlement.id());
        Map<String, Long> windowedTotals =
                repository.aggregateMeterEventsByWindow(principal.tenantId(), entitlement.id());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("entitlement", entitlement);
        details.put("meterEvents", meterEvents);
        details.put("windowedTotals", windowedTotals);
        return details;
    }

    public MeterUsageOutcome recordMeterUsage(
            PlatformAuthPrincipal principal,
            String entitlementId,
            RecordMeterUsageRequest request) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        validateNonBlank(entitlementId, "entitlementId");
        if (request == null) {
            throw new IllegalArgumentException("Meter usage request must not be null");
        }
        validateNonBlank(request.metricName(), "metricName");
        if (request.unitsDelta() <= 0L) {
            throw new IllegalArgumentException("unitsDelta must be greater than zero");
        }
        if (request.expectedVersion() < 1L) {
            throw new IllegalArgumentException("expectedVersion must be at least 1");
        }

        Instant now = clock.instant();
        BillingEntitlementRecord current =
                repository
                        .findEntitlement(principal.tenantId(), entitlementId.trim())
                        .orElseThrow(
                                () ->
                                        new NoSuchElementException(
                                                "ENTITLEMENT_NOT_FOUND: " + entitlementId));

        if (current.version() != request.expectedVersion()) {
            throw new R20BillingRepository.VersionConflictException(
                    "VERSION_CONFLICT: expected version "
                            + request.expectedVersion()
                            + " but current version is "
                            + current.version());
        }

        long newConsumed = Math.addExact(current.consumedUnits(), request.unitsDelta());
        if (current.hardCapEnabled() && newConsumed > current.monthlyQuotaUnits()) {
            recordCircuitBreakerFailure(principal.tenantId(), now);
            Map<String, Object> rejectData = new LinkedHashMap<>();
            rejectData.put("entitlementId", current.id());
            rejectData.put("metricName", request.metricName().trim());
            rejectData.put("requestedUnits", request.unitsDelta());
            rejectData.put("consumedUnits", current.consumedUnits());
            rejectData.put("monthlyQuotaUnits", current.monthlyQuotaUnits());
            rejectData.put("reason", "QUOTA_EXCEEDED");
            emitLedgerAndBroadcast(principal, current.id(), "QUOTA_EXCEEDED", 0L, rejectData, now);
            throw new IllegalStateException(
                    "QUOTA_EXCEEDED: hard cap reached for entitlement " + current.id());
        }

        long newOverage = Math.max(0L, newConsumed - current.monthlyQuotaUnits());
        long overageDelta = Math.max(0L, newOverage - current.overageUnits());
        String newStatus = newOverage > 0L ? "OVERAGE" : "ACTIVE";
        String windowBucket =
                request.windowBucket() == null || request.windowBucket().isBlank()
                        ? WINDOW_BUCKET_FORMATTER.format(now)
                        : request.windowBucket().trim();

        BillingEntitlementRecord updated =
                new BillingEntitlementRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.planTier(),
                        current.billingPeriod(),
                        current.monthlyQuotaUnits(),
                        newConsumed,
                        newOverage,
                        current.hardCapEnabled(),
                        newStatus,
                        current.stripeCustomerRef(),
                        current.payloadSha256(),
                        current.version() + 1L,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        MeterEventRecord meterEvent =
                new MeterEventRecord(
                        "mtr_" + UUID.randomUUID().toString().replace("-", ""),
                        current.id(),
                        current.tenantId(),
                        request.metricName().trim(),
                        windowBucket,
                        request.unitsDelta(),
                        overageDelta,
                        principal.principalId(),
                        now);

        BillingEntitlementRecord saved =
                repository.updateEntitlementAndInsertMeterEvent(
                        updated, request.expectedVersion(), meterEvent);
        Map<String, Long> windowedTotals =
                repository.aggregateMeterEventsByWindow(principal.tenantId(), saved.id());

        Map<String, Object> ledgerData = new LinkedHashMap<>();
        ledgerData.put("entitlementId", saved.id());
        ledgerData.put("meterEventId", meterEvent.id());
        ledgerData.put("metricName", meterEvent.metricName());
        ledgerData.put("windowBucket", meterEvent.windowBucket());
        ledgerData.put("unitsDelta", meterEvent.unitsDelta());
        ledgerData.put("consumedUnits", saved.consumedUnits());
        ledgerData.put("overageUnits", saved.overageUnits());
        ledgerData.put("entitlementStatus", saved.entitlementStatus());
        ledgerData.put("version", saved.version());
        emitLedgerAndBroadcast(
                principal,
                saved.id(),
                "METER_USAGE_RECORDED",
                meterEvent.unitsDelta(),
                ledgerData,
                now);

        return new MeterUsageOutcome(saved, meterEvent, windowedTotals);
    }

    public WebhookVerificationOutcome verifyStripeWebhook(
            PlatformAuthPrincipal principal, WebhookVerifyRequest request) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        if (request == null) {
            throw new IllegalArgumentException("Webhook verification request must not be null");
        }
        validateNonBlank(request.payload(), "payload");
        validateNonBlank(request.signatureHeader(), "signatureHeader");

        long tolerance =
                request.toleranceSeconds() != null && request.toleranceSeconds() > 0L
                        ? request.toleranceSeconds()
                        : DEFAULT_WEBHOOK_TOLERANCE_SECONDS;

        Instant now = clock.instant();
        ParsedStripeHeader parsed = parseStripeSignatureHeader(request.signatureHeader());
        if (parsed == null || parsed.v1Signatures().isEmpty()) {
            recordCircuitBreakerFailure(principal.tenantId(), now);
            return recordWebhookResult(principal, false, 0L, "MALFORMED_SIGNATURE_HEADER", now);
        }

        long nowEpoch = now.getEpochSecond();
        if (Math.abs(nowEpoch - parsed.timestampEpochSeconds()) > tolerance) {
            recordCircuitBreakerFailure(principal.tenantId(), now);
            return recordWebhookResult(
                    principal,
                    false,
                    parsed.timestampEpochSeconds(),
                    "TIMESTAMP_OUTSIDE_TOLERANCE",
                    now);
        }

        byte[] expectedHmacHexBytes =
                computeStripeSignatureHex(parsed.timestampEpochSeconds(), request.payload())
                        .getBytes(StandardCharsets.UTF_8);

        boolean matched = false;
        for (String candidateHex : parsed.v1Signatures()) {
            byte[] candidateBytes =
                    candidateHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(expectedHmacHexBytes, candidateBytes)) {
                matched = true;
                break;
            }
        }

        if (!matched) {
            recordCircuitBreakerFailure(principal.tenantId(), now);
            return recordWebhookResult(
                    principal, false, parsed.timestampEpochSeconds(), "SIGNATURE_MISMATCH", now);
        }

        return recordWebhookResult(
                principal, true, parsed.timestampEpochSeconds(), "VERIFIED", now);
    }

    public String computeStripeSignatureHeader(String payload, long timestampEpochSeconds) {
        validateNonBlank(payload, "payload");
        String hex = computeStripeSignatureHex(timestampEpochSeconds, payload);
        return "t=" + timestampEpochSeconds + ",v1=" + hex;
    }

    public boolean deleteEntitlement(PlatformAuthPrincipal principal, String entitlementId) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        validateNonBlank(entitlementId, "entitlementId");

        boolean deleted = repository.deleteEntitlement(principal.tenantId(), entitlementId.trim());
        if (!deleted) {
            throw new NoSuchElementException("ENTITLEMENT_NOT_FOUND: " + entitlementId);
        }

        Instant now = clock.instant();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("entitlementId", entitlementId.trim());
        data.put("deletedBy", principal.principalId());
        data.put("meterEventsCascaded", true);
        emitLedgerAndBroadcast(
                principal, entitlementId.trim(), "ENTITLEMENT_DELETED", 0L, data, now);
        return true;
    }

    public List<UsageLedgerRecord> listUsageLedger(PlatformAuthPrincipal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());
        return repository.listUsageLedger(principal.tenantId());
    }

    public SseEmitter openStream(PlatformAuthPrincipal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
        enforceGuards(principal.tenantId());

        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> tenantEmitters =
                sseEmittersByTenant.computeIfAbsent(
                        principal.tenantId(), k -> new CopyOnWriteArrayList<>());
        tenantEmitters.add(emitter);

        Runnable cleanup = () -> tenantEmitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        Instant now = clock.instant();
        Map<String, Object> welcomeData = new LinkedHashMap<>();
        welcomeData.put("status", "CONNECTED");
        welcomeData.put("tenantId", principal.tenantId());
        Map<String, Object> envelope =
                buildCloudEventEnvelope(
                        principal.tenantId(),
                        principal.tenantId(),
                        "STREAM_CONNECTED",
                        welcomeData,
                        now);
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(String.valueOf(envelope.get("id")))
                            .name(CLOUD_EVENT_TYPE)
                            .data(envelope));
        } catch (IOException ex) {
            tenantEmitters.remove(emitter);
        }
        return emitter;
    }

    private WebhookVerificationOutcome recordWebhookResult(
            PlatformAuthPrincipal principal,
            boolean valid,
            long timestampEpochSeconds,
            String reason,
            Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("valid", valid);
        data.put("timestampEpochSeconds", timestampEpochSeconds);
        data.put("reason", reason);
        emitLedgerAndBroadcast(
                principal,
                null,
                valid ? "WEBHOOK_VERIFIED" : "WEBHOOK_VERIFICATION_FAILED",
                0L,
                data,
                now);
        return new WebhookVerificationOutcome(
                valid, timestampEpochSeconds, reason, principal.correlationId());
    }

    private void emitLedgerAndBroadcast(
            PlatformAuthPrincipal principal,
            String entitlementId,
            String eventType,
            long unitsDelta,
            Map<String, Object> data,
            Instant now) {
        String subject = entitlementId != null ? entitlementId : principal.tenantId();
        Map<String, Object> cloudEvent =
                buildCloudEventEnvelope(principal.tenantId(), subject, eventType, data, now);
        String payloadJson = serializeJson(cloudEvent);
        UsageLedgerRecord entry =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        entitlementId,
                        eventType,
                        CLOUD_EVENT_TYPE,
                        principal.principalId(),
                        unitsDelta,
                        payloadJson,
                        principal.correlationId(),
                        now);
        repository.appendUsageLedger(entry);
        broadcastCloudEvent(principal.tenantId(), cloudEvent);
    }

    private Map<String, Object> buildCloudEventEnvelope(
            String tenantId,
            String subject,
            String eventType,
            Map<String, Object> data,
            Instant now) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("id", UUID.randomUUID().toString());
        envelope.put("source", CLOUD_EVENT_SOURCE);
        envelope.put("type", CLOUD_EVENT_TYPE);
        envelope.put("subject", subject);
        envelope.put("time", now.toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("tenantid", tenantId);
        envelope.put("eventtype", eventType);
        envelope.put("data", data);
        return envelope;
    }

    private void broadcastCloudEvent(String tenantId, Map<String, Object> envelope) {
        CopyOnWriteArrayList<SseEmitter> emitters = sseEmittersByTenant.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        String eventId = String.valueOf(envelope.get("id"));
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().id(eventId).name(CLOUD_EVENT_TYPE).data(envelope));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private void enforceGuards(String tenantId) {
        Instant now = clock.instant();
        rateLimiters
                .computeIfAbsent(
                        tenantId,
                        k ->
                                new AdaptiveTokenBucket(
                                        rateLimitCapacity, rateLimitRefillPerSecond, now))
                .consumeOrThrow(now);
        circuitBreakers
                .computeIfAbsent(tenantId, k -> new TenantCircuitBreaker())
                .checkAllowed(now);
    }

    private void recordCircuitBreakerFailure(String tenantId, Instant now) {
        circuitBreakers
                .computeIfAbsent(tenantId, k -> new TenantCircuitBreaker())
                .recordFailure(now);
    }

    private String computeStripeSignatureHex(long timestampEpochSeconds, String payload) {
        String signedPayload = timestampEpochSeconds + "." + payload;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(webhookSigningSecret, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(signedPayload.getBytes(StandardCharsets.UTF_8));
            return toLowerHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private record ParsedStripeHeader(long timestampEpochSeconds, List<String> v1Signatures) {}

    private static ParsedStripeHeader parseStripeSignatureHeader(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        Long timestamp = null;
        List<String> v1Sigs = new ArrayList<>();
        String[] parts = header.split(",");
        for (String part : parts) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq >= trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String val = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(val);
                } catch (NumberFormatException ex) {
                    return null;
                }
            } else if ("v1".equals(key) && !val.isBlank()) {
                v1Sigs.add(val);
            }
        }
        if (timestamp == null || v1Sigs.isEmpty()) {
            return null;
        }
        return new ParsedStripeHeader(timestamp, List.copyOf(v1Sigs));
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize billing event JSON", ex);
        }
    }

    private static String normalizePlanTier(String rawTier) {
        validateNonBlank(rawTier, "planTier");
        String normalized = rawTier.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PLAN_TIERS.contains(normalized)) {
            throw new IllegalArgumentException("planTier must be one of FREE, PRO, or ENTERPRISE");
        }
        return normalized;
    }

    private static String normalizeBillingPeriod(String rawPeriod) {
        if (rawPeriod == null || rawPeriod.isBlank()) {
            return "MONTHLY";
        }
        String normalized = rawPeriod.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_BILLING_PERIODS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "billingPeriod must be one of MONTHLY, ANNUAL, or CUSTOM");
        }
        return normalized;
    }

    private static long defaultQuotaForTier(String planTier) {
        return switch (planTier) {
            case "FREE" -> 1_000L;
            case "PRO" -> 50_000L;
            case "ENTERPRISE" -> 500_000L;
            default -> throw new IllegalArgumentException("Unsupported planTier: " + planTier);
        };
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        if (headerKey != null && !headerKey.isBlank()) {
            return headerKey.trim();
        }
        if (bodyKey != null && !bodyKey.isBlank()) {
            return bodyKey.trim();
        }
        return "auto-" + UUID.randomUUID();
    }

    private static String computeEntitlementPayloadSha256(
            String planTier,
            String billingPeriod,
            long monthlyQuota,
            boolean hardCapEnabled,
            String stripeCustomerRef) {
        String canonical =
                planTier
                        + "|"
                        + billingPeriod
                        + "|"
                        + monthlyQuota
                        + "|"
                        + hardCapEnabled
                        + "|"
                        + (stripeCustomerRef == null ? "" : stripeCustomerRef);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toLowerHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static byte[] resolveWebhookSecret(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            return configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }

    private static String toLowerHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static void validateNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
    }
}
