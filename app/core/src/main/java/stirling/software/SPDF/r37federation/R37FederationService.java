package stirling.software.SPDF.r37federation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r37federation.R37FederationModels.ApiErrorException;
import stirling.software.SPDF.r37federation.R37FederationModels.CloudEventEnvelope;
import stirling.software.SPDF.r37federation.R37FederationModels.CreateShareRequest;
import stirling.software.SPDF.r37federation.R37FederationModels.CreateShareResult;
import stirling.software.SPDF.r37federation.R37FederationModels.FederatedShareRecord;
import stirling.software.SPDF.r37federation.R37FederationModels.UpdateShareRequest;
import stirling.software.SPDF.r37federation.R37FederationModels.UsageEntry;
import stirling.software.SPDF.r37federation.R37FederationModels.UsageSummaryResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F37 Cross-Org Federated Sharing & Data Marketplace.
 *
 * <p>Provides SHA-256 payload digests, HMAC-SHA256 share-token seals verified in constant time,
 * per-tenant sliding-window circuit breaking, per-tenant adaptive token-bucket rate limiting,
 * idempotency deduplication, optimistic locking, immutable usage ledger writes, CloudEvents 1.0
 * envelopes, and SSE fan-out.
 */
@Service
public class R37FederationService {

    public static final String EVENT_SOURCE =
            "urn:stirling:pdf:r43:f37:cross-org-federated-sharing-data-marketplace";
    public static final Set<String> VALID_SCOPES = Set.of("READ_ONLY", "DERIVATIVE", "FULL_SYNC");
    public static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "PAUSED", "REVOKED");

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-zA-Z0-9._:/-]{2,128}$");

    private static final int DEFAULT_CB_FAILURE_THRESHOLD = 5;
    private static final Duration DEFAULT_CB_WINDOW = Duration.ofSeconds(30);
    private static final Duration DEFAULT_CB_OPEN_DURATION = Duration.ofSeconds(30);

    private static final double DEFAULT_BUCKET_CAPACITY = 60.0;
    private static final double DEFAULT_REFILL_PER_SECOND = 1.0;

    private final R37FederationRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final Clock clock;
    private final double bucketCapacity;
    private final double refillPerSecond;

    private final ConcurrentHashMap<String, SlidingWindowBreaker> breakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();

    @Autowired
    public R37FederationService(
            R37FederationRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r37.federation.hmac-secret:${STIRLING_PLATFORM_HMAC_SECRET:}}")
                    String configuredSecret) {
        this(
                repository,
                objectMapper,
                resolveHmacKey(configuredSecret),
                Clock.systemUTC(),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R37FederationService(
            R37FederationRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            Clock clock,
            double bucketCapacity,
            double refillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = bucketCapacity;
        this.refillPerSecond = refillPerSecond;
    }

    public CreateShareResult createShare(
            String tenantId,
            String actorId,
            String idempotencyKey,
            String correlationId,
            CreateShareRequest request) {
        checkGuardRails(tenantId);
        try {
            String normalizedKey = requireIdempotencyKey(idempotencyKey);
            validateCreateRequest(request);
            Instant now = clock.instant();
            String payloadSha = computeCreatePayloadSha256(tenantId, request);

            Optional<FederatedShareRecord> existingOpt =
                    repository.findByIdempotencyKey(tenantId, normalizedKey);
            if (existingOpt.isPresent()) {
                FederatedShareRecord existing = existingOpt.get();
                if (!constantTimeEqualsHex(existing.payloadSha256(), payloadSha)) {
                    throw new ApiErrorException(
                            409,
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency-Key already used with a divergent payload",
                            false);
                }
                repository.recordUsage(
                        new UsageEntry(
                                newId("usg_"),
                                tenantId,
                                existing.id(),
                                "REPLAY",
                                actorId,
                                normalizedKey,
                                existing.revenueShareBps(),
                                200,
                                "stirling.federation.share.replayed",
                                correlationId,
                                now));
                return new CreateShareResult(existing, true);
            }

            String id = newId("fsh_");
            String shareHmac =
                    computeShareTokenHmac(
                            tenantId,
                            id,
                            request.targetOrgId().trim(),
                            request.datasetSlug().trim(),
                            request.accessScope().trim(),
                            request.revenueShareBps(),
                            request.manifestSha256().toLowerCase(),
                            request.expiresAt(),
                            "ACTIVE",
                            1);

            FederatedShareRecord created =
                    new FederatedShareRecord(
                            id,
                            tenantId,
                            normalizedKey,
                            request.targetOrgId().trim(),
                            request.datasetSlug().trim(),
                            request.accessScope().trim(),
                            request.revenueShareBps(),
                            request.manifestSha256().toLowerCase(),
                            shareHmac,
                            request.expiresAt(),
                            "ACTIVE",
                            payloadSha,
                            1,
                            actorId,
                            now,
                            now);

            repository.insert(created);
            repository.recordUsage(
                    new UsageEntry(
                            newId("usg_"),
                            tenantId,
                            created.id(),
                            "CREATE",
                            actorId,
                            normalizedKey,
                            created.revenueShareBps(),
                            201,
                            "stirling.federation.share.created",
                            correlationId,
                            now));
            recordSuccess(tenantId);
            publishEvent(
                    "stirling.federation.share.created",
                    created.id(),
                    tenantId,
                    correlationId,
                    Map.of(
                            "shareId", created.id(),
                            "tenantId", tenantId,
                            "targetOrgId", created.targetOrgId(),
                            "datasetSlug", created.datasetSlug(),
                            "accessScope", created.accessScope(),
                            "revenueShareBps", created.revenueShareBps(),
                            "status", created.status(),
                            "version", created.version()));
            return new CreateShareResult(created, false);
        } catch (ApiErrorException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordFailure(tenantId);
            }
            throw ex;
        }
    }

    public List<FederatedShareRecord> listShares(
            String tenantId, String actorId, String statusFilter, String correlationId) {
        checkGuardRails(tenantId);
        if (statusFilter != null
                && !statusFilter.isBlank()
                && !VALID_STATUSES.contains(statusFilter.trim())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_STATUS_FILTER",
                    "Status filter must be one of ACTIVE, PAUSED, REVOKED",
                    false);
        }
        List<FederatedShareRecord> shares = repository.listByTenant(tenantId, statusFilter);
        repository.recordUsage(
                new UsageEntry(
                        newId("usg_"),
                        tenantId,
                        null,
                        "LIST",
                        actorId,
                        null,
                        0,
                        200,
                        "stirling.federation.share.listed",
                        correlationId,
                        clock.instant()));
        recordSuccess(tenantId);
        return shares;
    }

    public FederatedShareRecord getShare(
            String tenantId, String actorId, String id, String correlationId) {
        checkGuardRails(tenantId);
        FederatedShareRecord share =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "SHARE_NOT_FOUND",
                                                "Federated share not found for tenant",
                                                false));
        repository.recordUsage(
                new UsageEntry(
                        newId("usg_"),
                        tenantId,
                        share.id(),
                        "READ",
                        actorId,
                        null,
                        share.revenueShareBps(),
                        200,
                        "stirling.federation.share.read",
                        correlationId,
                        clock.instant()));
        recordSuccess(tenantId);
        return share;
    }

    public FederatedShareRecord updateShare(
            String tenantId,
            String actorId,
            String id,
            String correlationId,
            UpdateShareRequest request) {
        checkGuardRails(tenantId);
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400,
                    "MISSING_EXPECTED_VERSION",
                    "expectedVersion (>= 1) is required for optimistic locking",
                    false);
        }

        FederatedShareRecord existing =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "SHARE_NOT_FOUND",
                                                "Federated share not found for tenant",
                                                false));

        if (existing.version() != request.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "VERSION_CONFLICT",
                    "Share version mismatch: expected "
                            + request.expectedVersion()
                            + " but found "
                            + existing.version(),
                    false);
        }

        String nextScope =
                request.accessScope() == null || request.accessScope().isBlank()
                        ? existing.accessScope()
                        : request.accessScope().trim();
        int nextBps =
                request.revenueShareBps() == null
                        ? existing.revenueShareBps()
                        : request.revenueShareBps();
        String nextStatus =
                request.status() == null || request.status().isBlank()
                        ? existing.status()
                        : request.status().trim();
        Instant nextExpiresAt =
                request.expiresAt() == null ? existing.expiresAt() : request.expiresAt();

        validateScope(nextScope);
        validateBps(nextBps);
        validateStatus(nextStatus);
        validateFutureExpiry(nextExpiresAt);

        int nextVersion = existing.version() + 1;
        Instant now = clock.instant();
        String nextPayloadSha =
                computeCreatePayloadSha256(
                        tenantId,
                        new CreateShareRequest(
                                existing.targetOrgId(),
                                existing.datasetSlug(),
                                nextScope,
                                nextBps,
                                existing.manifestSha256(),
                                nextExpiresAt));
        String nextHmac =
                computeShareTokenHmac(
                        tenantId,
                        existing.id(),
                        existing.targetOrgId(),
                        existing.datasetSlug(),
                        nextScope,
                        nextBps,
                        existing.manifestSha256(),
                        nextExpiresAt,
                        nextStatus,
                        nextVersion);

        FederatedShareRecord updated =
                repository
                        .updateWithOptimisticLock(
                                tenantId,
                                id,
                                existing.version(),
                                nextScope,
                                nextBps,
                                nextStatus,
                                nextExpiresAt,
                                nextPayloadSha,
                                nextHmac,
                                now)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                409,
                                                "VERSION_CONFLICT",
                                                "Concurrent modification detected",
                                                false));

        repository.recordUsage(
                new UsageEntry(
                        newId("usg_"),
                        tenantId,
                        updated.id(),
                        "UPDATE",
                        actorId,
                        null,
                        updated.revenueShareBps(),
                        200,
                        "stirling.federation.share.updated",
                        correlationId,
                        now));
        recordSuccess(tenantId);
        publishEvent(
                "stirling.federation.share.updated",
                updated.id(),
                tenantId,
                correlationId,
                Map.of(
                        "shareId", updated.id(),
                        "tenantId", tenantId,
                        "accessScope", updated.accessScope(),
                        "revenueShareBps", updated.revenueShareBps(),
                        "status", updated.status(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteShare(String tenantId, String actorId, String id, String correlationId) {
        checkGuardRails(tenantId);
        FederatedShareRecord existing =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "SHARE_NOT_FOUND",
                                                "Federated share not found for tenant",
                                                false));

        boolean deleted = repository.deleteById(tenantId, id);
        if (!deleted) {
            throw new ApiErrorException(
                    404, "SHARE_NOT_FOUND", "Federated share not found for tenant", false);
        }

        Instant now = clock.instant();
        repository.recordUsage(
                new UsageEntry(
                        newId("usg_"),
                        tenantId,
                        null,
                        "DELETE",
                        actorId,
                        null,
                        existing.revenueShareBps(),
                        204,
                        "stirling.federation.share.deleted",
                        correlationId,
                        now));
        recordSuccess(tenantId);
        publishEvent(
                "stirling.federation.share.deleted",
                existing.id(),
                tenantId,
                correlationId,
                Map.of(
                        "shareId", existing.id(),
                        "tenantId", tenantId,
                        "targetOrgId", existing.targetOrgId(),
                        "datasetSlug", existing.datasetSlug()));
    }

    public UsageSummaryResponse getUsageSummary(String tenantId) {
        checkGuardRails(tenantId);
        UsageSummaryResponse summary = repository.summarizeUsage(tenantId);
        recordSuccess(tenantId);
        return summary;
    }

    public SseEmitter subscribeEvents(String tenantId) {
        checkGuardRails(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
        emitters.add(emitter);
        Runnable cleanup = () -> emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        return emitter;
    }

    public boolean verifyShareTokenSeal(FederatedShareRecord record) {
        String expected =
                computeShareTokenHmac(
                        record.tenantId(),
                        record.id(),
                        record.targetOrgId(),
                        record.datasetSlug(),
                        record.accessScope(),
                        record.revenueShareBps(),
                        record.manifestSha256(),
                        record.expiresAt(),
                        record.status(),
                        record.version());
        return constantTimeEqualsHex(record.shareTokenHmac(), expected);
    }

    public void recordFailure(String tenantId) {
        breakers.computeIfAbsent(tenantId, k -> new SlidingWindowBreaker(clock)).recordFailure();
    }

    public void recordSuccess(String tenantId) {
        SlidingWindowBreaker breaker = breakers.get(tenantId);
        if (breaker != null) {
            breaker.recordSuccess();
        }
    }

    public CloudEventEnvelope buildCloudEvent(
            String type, String subject, Map<String, Object> data) {
        return new CloudEventEnvelope(
                "1.0",
                UUID.randomUUID().toString(),
                EVENT_SOURCE,
                type,
                clock.instant().toString(),
                "application/json",
                subject,
                data);
    }

    private void publishEvent(
            String type,
            String subject,
            String tenantId,
            String correlationId,
            Map<String, Object> data) {
        Map<String, Object> enriched = new LinkedHashMap<>(data);
        enriched.put("correlationId", correlationId);
        CloudEventEnvelope envelope = buildCloudEvent(type, subject, enriched);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (JacksonException ex) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(envelope.id())
                                .name(envelope.type())
                                .data(json, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private void checkGuardRails(String tenantId) {
        SlidingWindowBreaker breaker =
                breakers.computeIfAbsent(tenantId, k -> new SlidingWindowBreaker(clock));
        if (breaker.isOpen()) {
            throw new ApiErrorException(
                    503,
                    "CIRCUIT_OPEN",
                    "Circuit breaker open for tenant due to repeated failures",
                    true);
        }
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId, k -> new TokenBucket(bucketCapacity, refillPerSecond, clock));
        if (!bucket.tryConsume(1.0)) {
            throw new ApiErrorException(
                    429, "RATE_LIMITED", "Rate limit exceeded for tenant", true);
        }
    }

    private void validateCreateRequest(CreateShareRequest req) {
        if (req == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required", false);
        }
        if (req.targetOrgId() == null
                || !SLUG_PATTERN.matcher(req.targetOrgId().trim()).matches()) {
            throw new ApiErrorException(
                    422, "INVALID_TARGET_ORG", "targetOrgId must be 2-128 safe chars", false);
        }
        if (req.datasetSlug() == null
                || !SLUG_PATTERN.matcher(req.datasetSlug().trim()).matches()) {
            throw new ApiErrorException(
                    422, "INVALID_DATASET_SLUG", "datasetSlug must be 2-128 safe chars", false);
        }
        validateScope(req.accessScope());
        validateBps(req.revenueShareBps());
        if (req.manifestSha256() == null
                || !HEX_64.matcher(req.manifestSha256().trim()).matches()) {
            throw new ApiErrorException(
                    422,
                    "INVALID_MANIFEST_SHA256",
                    "manifestSha256 must be a 64-character hex string",
                    false);
        }
        validateFutureExpiry(req.expiresAt());
    }

    private void validateScope(String scope) {
        if (scope == null || !VALID_SCOPES.contains(scope.trim())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_ACCESS_SCOPE",
                    "accessScope must be one of READ_ONLY, DERIVATIVE, FULL_SYNC",
                    false);
        }
    }

    private void validateStatus(String status) {
        if (status == null || !VALID_STATUSES.contains(status.trim())) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be one of ACTIVE, PAUSED, REVOKED", false);
        }
    }

    private void validateBps(Integer bps) {
        if (bps == null || bps < 0 || bps > 10000) {
            throw new ApiErrorException(
                    422,
                    "INVALID_REVENUE_SHARE_BPS",
                    "revenueShareBps must be between 0 and 10000",
                    false);
        }
    }

    private void validateFutureExpiry(Instant expiresAt) {
        if (expiresAt == null || !expiresAt.isAfter(clock.instant())) {
            throw new ApiErrorException(
                    422, "INVALID_EXPIRES_AT", "expiresAt must be a future timestamp", false);
        }
    }

    private static String requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > 128) {
            throw new ApiErrorException(
                    400,
                    "MISSING_IDEMPOTENCY_KEY",
                    "Idempotency-Key header (1-128 chars) is required",
                    false);
        }
        return key.trim();
    }

    private String computeCreatePayloadSha256(String tenantId, CreateShareRequest req) {
        String canonical =
                tenantId
                        + "|"
                        + req.targetOrgId().trim()
                        + "|"
                        + req.datasetSlug().trim()
                        + "|"
                        + req.accessScope().trim()
                        + "|"
                        + req.revenueShareBps()
                        + "|"
                        + req.manifestSha256().trim().toLowerCase()
                        + "|"
                        + req.expiresAt().toString();
        return sha256Hex(canonical);
    }

    private String computeShareTokenHmac(
            String tenantId,
            String id,
            String targetOrgId,
            String datasetSlug,
            String accessScope,
            int revenueShareBps,
            String manifestSha256,
            Instant expiresAt,
            String status,
            int version) {
        String input =
                tenantId
                        + "|"
                        + id
                        + "|"
                        + targetOrgId
                        + "|"
                        + datasetSlug
                        + "|"
                        + accessScope
                        + "|"
                        + revenueShareBps
                        + "|"
                        + manifestSha256.toLowerCase()
                        + "|"
                        + expiresAt.toString()
                        + "|"
                        + status
                        + "|"
                        + version;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            return toHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static boolean constantTimeEqualsHex(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.toLowerCase().getBytes(StandardCharsets.UTF_8),
                b.toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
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
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    private static final class SlidingWindowBreaker {
        private final Clock clock;
        private final Deque<Instant> failures = new ArrayDeque<>();
        private Instant openUntil = Instant.EPOCH;

        SlidingWindowBreaker(Clock clock) {
            this.clock = clock;
        }

        synchronized boolean isOpen() {
            Instant now = clock.instant();
            if (now.isBefore(openUntil)) {
                return true;
            }
            prune(now);
            return false;
        }

        synchronized void recordFailure() {
            Instant now = clock.instant();
            prune(now);
            failures.addLast(now);
            if (failures.size() >= DEFAULT_CB_FAILURE_THRESHOLD) {
                openUntil = now.plus(DEFAULT_CB_OPEN_DURATION);
                failures.clear();
            }
        }

        synchronized void recordSuccess() {
            failures.clear();
            openUntil = Instant.EPOCH;
        }

        private void prune(Instant now) {
            Instant cutoff = now.minus(DEFAULT_CB_WINDOW);
            while (!failures.isEmpty() && failures.peekFirst().isBefore(cutoff)) {
                failures.removeFirst();
            }
        }
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSecond;
        private final Clock clock;
        private double tokens;
        private Instant lastRefill;

        TokenBucket(double capacity, double refillPerSecond, Clock clock) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.clock = clock;
            this.tokens = capacity;
            this.lastRefill = clock.instant();
        }

        synchronized boolean tryConsume(double amount) {
            Instant now = clock.instant();
            double elapsedSeconds =
                    Math.max(0.0, Duration.between(lastRefill, now).toMillis() / 1000.0);
            if (elapsedSeconds > 0.0) {
                tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
                lastRefill = now;
            }
            if (tokens >= amount) {
                tokens -= amount;
                return true;
            }
            return false;
        }
    }
}
