package stirling.software.SPDF.r25flags;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r25flags.R25FlagsModels.CloudEventEnvelope;
import stirling.software.SPDF.r25flags.R25FlagsModels.CreateFlagOutcome;
import stirling.software.SPDF.r25flags.R25FlagsModels.CreateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.EvaluateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.FeatureFlagRecord;
import stirling.software.SPDF.r25flags.R25FlagsModels.FlagEvaluationResult;
import stirling.software.SPDF.r25flags.R25FlagsModels.UpdateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Business logic service for R43-F25 (R16 Feature Flags & Controlled Rollout SDK).
 *
 * <p>Implements cryptographic SHA-256 deterministic sticky bucketing, kill-switch and exact-match
 * targeting overrides, per-tenant adaptive token-bucket rate limiting, immutable usage ledger
 * recording, and CloudEvents 1.0 SSE streaming.
 */
@Service
public class R25FlagsService {

    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.r16_feature_flags_controlled_rollout_sdk.v1";
    public static final String CLOUD_EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/r16-feature-flags-controlled-rollout-sdk";

    private static final Pattern FLAG_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{2,128}$");
    private static final long DEFAULT_RATE_LIMIT_CAPACITY = 120L;
    private static final double DEFAULT_REFILL_TOKENS_PER_SECOND = 2.0;

    public static final class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }
    }

    public static final class FlagNotFoundException extends RuntimeException {
        public FlagNotFoundException(String message) {
            super(message);
        }
    }

    public static final class TenantAccessDeniedException extends RuntimeException {
        public TenantAccessDeniedException(String message) {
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

    private static final class AdaptiveTokenBucket {
        private final double maxTokens;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillMillis;

        AdaptiveTokenBucket(double maxTokens, double refillPerSecond, long nowMillis) {
            this.maxTokens = maxTokens;
            this.refillPerSecond = refillPerSecond;
            this.tokens = maxTokens;
            this.lastRefillMillis = nowMillis;
        }

        synchronized boolean tryConsume(long nowMillis) {
            if (nowMillis > lastRefillMillis) {
                double elapsedSeconds = (nowMillis - lastRefillMillis) / 1000.0;
                tokens = Math.min(maxTokens, tokens + elapsedSeconds * refillPerSecond);
                lastRefillMillis = nowMillis;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        synchronized long estimateRetryAfterSeconds() {
            if (refillPerSecond <= 0.0) {
                return 60L;
            }
            double needed = Math.max(0.0, 1.0 - tokens);
            return Math.max(1L, (long) Math.ceil(needed / refillPerSecond));
        }
    }

    private final R25FlagsRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final double rateLimitCapacity;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, AdaptiveTokenBucket> rateBucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R25FlagsService(
            R25FlagsRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r25flags.rate-limit.capacity:120}") double rateLimitCapacity,
            @Value("${stirling.r25flags.rate-limit.refill-per-sec:2.0}")
                    double refillTokensPerSecond) {
        this(repository, objectMapper, Clock.systemUTC(), rateLimitCapacity, refillTokensPerSecond);
    }

    public R25FlagsService(R25FlagsRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_CAPACITY,
                DEFAULT_REFILL_TOKENS_PER_SECOND);
    }

    public R25FlagsService(
            R25FlagsRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            double rateLimitCapacity,
            double refillTokensPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1.0, rateLimitCapacity);
        this.refillTokensPerSecond = Math.max(0.0, refillTokensPerSecond);
    }

    public CreateFlagOutcome createFlag(
            PlatformAuthPrincipal principal, String idempotencyKey, CreateFlagRequest request) {
        consumeRateLimit(principal.tenantId());
        if (request == null) {
            throw new ValidationException("Request body must not be null");
        }
        String flagKey = validateFlagKey(request.flagKey());
        double rolloutPercentage =
                validateRolloutPercentage(
                        request.rolloutPercentage() == null ? 0.0 : request.rolloutPercentage());
        boolean enabled = request.enabled() == null || request.enabled();
        String description = request.description() == null ? "" : request.description().trim();
        Map<String, String> targetingRules = sanitizeStringMap(request.targetingRules());
        List<String> variants = sanitizeVariants(request.variants());
        String salt =
                (request.salt() == null || request.salt().isBlank())
                        ? "salt_" + flagKey
                        : request.salt().trim();

        String resolvedIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "idem_" + UUID.randomUUID()
                        : idempotencyKey.trim();
        if (resolvedIdemKey.length() > 128) {
            throw new ValidationException("Idempotency-Key must be at most 128 characters");
        }

        String payloadSha256 =
                computeCanonicalCreatePayloadSha256(
                        flagKey,
                        description,
                        enabled,
                        rolloutPercentage,
                        targetingRules,
                        variants,
                        salt);

        Instant now = clock.instant();
        FeatureFlagRecord candidate =
                new FeatureFlagRecord(
                        "flg_" + UUID.randomUUID(),
                        principal.tenantId(),
                        resolvedIdemKey,
                        flagKey,
                        description,
                        enabled,
                        rolloutPercentage,
                        targetingRules,
                        variants,
                        salt,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        CreateFlagOutcome outcome = repository.createFlag(candidate);
        if (!outcome.replayed()) {
            recordUsage(
                    principal,
                    outcome.flag().id(),
                    outcome.flag().flagKey(),
                    "FLAG_CREATED",
                    Map.of(
                            "enabled", outcome.flag().enabled(),
                            "rolloutPercentage", outcome.flag().rolloutPercentage(),
                            "version", outcome.flag().version()));
            publishCloudEvent(
                    principal.tenantId(),
                    "flag.created",
                    outcome.flag().id(),
                    Map.of(
                            "action", "FLAG_CREATED",
                            "flagId", outcome.flag().id(),
                            "flagKey", outcome.flag().flagKey(),
                            "enabled", outcome.flag().enabled(),
                            "rolloutPercentage", outcome.flag().rolloutPercentage(),
                            "version", outcome.flag().version()));
        }
        return outcome;
    }

    public List<FeatureFlagRecord> listFlags(PlatformAuthPrincipal principal) {
        consumeRateLimit(principal.tenantId());
        return repository.listByTenant(principal.tenantId());
    }

    public FeatureFlagRecord getFlag(PlatformAuthPrincipal principal, String id) {
        consumeRateLimit(principal.tenantId());
        return loadFlagForTenant(principal.tenantId(), id);
    }

    public FeatureFlagRecord updateFlag(
            PlatformAuthPrincipal principal, String id, UpdateFlagRequest request) {
        consumeRateLimit(principal.tenantId());
        if (request == null) {
            throw new ValidationException("Update request body must not be null");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new ValidationException("expectedVersion must be a positive integer");
        }

        FeatureFlagRecord existing = loadFlagForTenant(principal.tenantId(), id);

        String description =
                request.description() == null
                        ? existing.description()
                        : request.description().trim();
        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();
        double rolloutPercentage =
                request.rolloutPercentage() == null
                        ? existing.rolloutPercentage()
                        : validateRolloutPercentage(request.rolloutPercentage());
        Map<String, String> targetingRules =
                request.targetingRules() == null
                        ? existing.targetingRules()
                        : sanitizeStringMap(request.targetingRules());
        List<String> variants =
                request.variants() == null
                        ? existing.variants()
                        : sanitizeVariants(request.variants());
        String salt =
                (request.salt() == null || request.salt().isBlank())
                        ? existing.salt()
                        : request.salt().trim();

        FeatureFlagRecord updated =
                repository
                        .updateFlag(
                                principal.tenantId(),
                                id,
                                request.expectedVersion(),
                                description,
                                enabled,
                                rolloutPercentage,
                                targetingRules,
                                variants,
                                salt,
                                clock.instant())
                        .orElseThrow(
                                () -> new FlagNotFoundException("Feature flag not found: " + id));

        recordUsage(
                principal,
                updated.id(),
                updated.flagKey(),
                "FLAG_UPDATED",
                Map.of(
                        "enabled", updated.enabled(),
                        "rolloutPercentage", updated.rolloutPercentage(),
                        "version", updated.version()));
        publishCloudEvent(
                principal.tenantId(),
                "flag.updated",
                updated.id(),
                Map.of(
                        "action", "FLAG_UPDATED",
                        "flagId", updated.id(),
                        "flagKey", updated.flagKey(),
                        "enabled", updated.enabled(),
                        "rolloutPercentage", updated.rolloutPercentage(),
                        "version", updated.version()));
        return updated;
    }

    public FlagEvaluationResult evaluateFlag(
            PlatformAuthPrincipal principal, String id, EvaluateFlagRequest request) {
        consumeRateLimit(principal.tenantId());
        if (request == null || request.subjectId() == null || request.subjectId().isBlank()) {
            throw new ValidationException("subjectId is required");
        }
        String subjectId = request.subjectId().trim();
        if (subjectId.length() > 256) {
            throw new ValidationException("subjectId must be at most 256 characters");
        }
        Map<String, String> attributes = sanitizeStringMap(request.targetingAttributes());

        FeatureFlagRecord flag = loadFlagForTenant(principal.tenantId(), id);

        int sha256Int = computeStickyHashInt(flag.salt(), flag.flagKey(), subjectId);
        double bucket = Math.floorMod(sha256Int, 10000) / 100.0;

        boolean matched;
        String variant;
        String reason;

        if (!flag.enabled()) {
            matched = false;
            variant = "off";
            reason = "KILL_SWITCH";
        } else if (matchesTargetingRules(flag.targetingRules(), attributes)) {
            matched = true;
            variant =
                    flag.targetingRules()
                            .getOrDefault("_variant", selectVariant(flag.variants(), sha256Int));
            reason = "TARGETING_OVERRIDE";
        } else if (bucket < flag.rolloutPercentage()) {
            matched = true;
            variant = selectVariant(flag.variants(), sha256Int);
            reason = "ROLLOUT_MATCH";
        } else {
            matched = false;
            variant = "off";
            reason = "ROLLOUT_MISS";
        }

        FlagEvaluationResult result =
                new FlagEvaluationResult(
                        "evl_" + UUID.randomUUID(),
                        flag.id(),
                        flag.tenantId(),
                        flag.flagKey(),
                        subjectId,
                        bucket,
                        matched,
                        variant,
                        reason,
                        attributes,
                        principal.principalId(),
                        clock.instant());

        repository.saveEvaluation(result);
        recordUsage(
                principal,
                flag.id(),
                flag.flagKey(),
                "FLAG_EVALUATED",
                Map.of(
                        "subjectId", subjectId,
                        "bucket", bucket,
                        "matched", matched,
                        "variant", variant,
                        "reason", reason));
        publishCloudEvent(
                principal.tenantId(),
                "flag.evaluated",
                flag.id(),
                Map.of(
                        "action", "FLAG_EVALUATED",
                        "evaluationId", result.evaluationId(),
                        "flagId", flag.id(),
                        "flagKey", flag.flagKey(),
                        "subjectId", subjectId,
                        "bucket", bucket,
                        "matched", matched,
                        "variant", variant,
                        "reason", reason));
        return result;
    }

    public boolean deleteFlag(PlatformAuthPrincipal principal, String id) {
        consumeRateLimit(principal.tenantId());
        FeatureFlagRecord existing = loadFlagForTenant(principal.tenantId(), id);
        boolean deleted = repository.deleteFlag(principal.tenantId(), id);
        if (!deleted) {
            throw new FlagNotFoundException("Feature flag not found: " + id);
        }
        recordUsage(
                principal,
                existing.id(),
                existing.flagKey(),
                "FLAG_DELETED",
                Map.of("version", existing.version()));
        publishCloudEvent(
                principal.tenantId(),
                "flag.deleted",
                existing.id(),
                Map.of(
                        "action", "FLAG_DELETED",
                        "flagId", existing.id(),
                        "flagKey", existing.flagKey()));
        return true;
    }

    public List<UsageLedgerRecord> listUsage(PlatformAuthPrincipal principal) {
        consumeRateLimit(principal.tenantId());
        return repository.listUsage(principal.tenantId());
    }

    public List<FlagEvaluationResult> listEvaluations(PlatformAuthPrincipal principal, String id) {
        consumeRateLimit(principal.tenantId());
        return repository.listEvaluationsByFlag(principal.tenantId(), id);
    }

    public SseEmitter subscribe(PlatformAuthPrincipal principal) {
        consumeRateLimit(principal.tenantId());
        SseEmitter emitter = new SseEmitter(60_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(
                        principal.tenantId(), k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        CloudEventEnvelope connected =
                buildCloudEvent(
                        "stream.connected",
                        principal.tenantId(),
                        Map.of(
                                "tenantId", principal.tenantId(),
                                "principalId", principal.principalId(),
                                "status", "CONNECTED"));
        try {
            emitter.send(SseEmitter.event().name("connected").id(connected.id()).data(connected));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    /**
     * Deterministic SHA-256 sticky bucketing in the range {@code [0.00, 99.99]} over {@code salt +
     * ":" + flagKey + ":" + subjectId}.
     */
    public static double computeStickyBucket(String salt, String flagKey, String subjectId) {
        int sha256Int = computeStickyHashInt(salt, flagKey, subjectId);
        return Math.floorMod(sha256Int, 10000) / 100.0;
    }

    private static int computeStickyHashInt(String salt, String flagKey, String subjectId) {
        String input = salt + ":" + flagKey + ":" + subjectId;
        byte[] digest = sha256Bytes(input);
        return ((digest[0] & 0xFF) << 24)
                | ((digest[1] & 0xFF) << 16)
                | ((digest[2] & 0xFF) << 8)
                | (digest[3] & 0xFF);
    }

    private static boolean matchesTargetingRules(
            Map<String, String> targetingRules, Map<String, String> attributes) {
        if (targetingRules == null || targetingRules.isEmpty()) {
            return false;
        }
        boolean hasCondition = false;
        for (Map.Entry<String, String> rule : targetingRules.entrySet()) {
            if ("_variant".equals(rule.getKey())) {
                continue;
            }
            hasCondition = true;
            String actual = attributes.get(rule.getKey());
            if (!Objects.equals(rule.getValue(), actual)) {
                return false;
            }
        }
        return hasCondition;
    }

    private static String selectVariant(List<String> variants, int sha256Int) {
        if (variants == null || variants.isEmpty()) {
            return "on";
        }
        return variants.get(Math.floorMod(sha256Int, variants.size()));
    }

    private FeatureFlagRecord loadFlagForTenant(String tenantId, String id) {
        if (id == null || id.isBlank()) {
            throw new ValidationException("Flag id must not be blank");
        }
        Optional<FeatureFlagRecord> anyTenant = repository.findByIdAnyTenant(id);
        if (anyTenant.isEmpty()) {
            throw new FlagNotFoundException("Feature flag not found: " + id);
        }
        FeatureFlagRecord found = anyTenant.get();
        if (!found.tenantId().equals(tenantId)) {
            throw new TenantAccessDeniedException(
                    "Cross-tenant access denied for feature flag: " + id);
        }
        return found;
    }

    private void consumeRateLimit(String tenantId) {
        long nowMillis = clock.millis();
        AdaptiveTokenBucket bucket =
                rateBucketsByTenant.computeIfAbsent(
                        tenantId,
                        k ->
                                new AdaptiveTokenBucket(
                                        rateLimitCapacity, refillTokensPerSecond, nowMillis));
        if (!bucket.tryConsume(nowMillis)) {
            throw new RateLimitExceededException(
                    "Rate limit exceeded for tenant " + tenantId,
                    bucket.estimateRetryAfterSeconds());
        }
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String flagId,
            String flagKey,
            String action,
            Map<String, Object> metadata) {
        UsageLedgerRecord ledgerRecord =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID(),
                        principal.tenantId(),
                        flagId,
                        flagKey,
                        action,
                        principal.principalId(),
                        1L,
                        Map.copyOf(metadata),
                        clock.instant());
        repository.appendUsage(ledgerRecord);
    }

    private CloudEventEnvelope buildCloudEvent(
            String eventName, String subject, Map<String, Object> data) {
        Map<String, Object> enriched = new LinkedHashMap<>(data);
        enriched.putIfAbsent("event", eventName);
        return new CloudEventEnvelope(
                "1.0",
                "ce_" + UUID.randomUUID(),
                CLOUD_EVENT_SOURCE,
                CLOUD_EVENT_TYPE,
                subject,
                clock.instant().toString(),
                "application/json",
                Map.copyOf(enriched));
    }

    private void publishCloudEvent(
            String tenantId, String eventName, String subject, Map<String, Object> data) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByTenant.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope = buildCloudEvent(eventName, subject, data);
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(eventName).id(envelope.id()).data(envelope));
            } catch (IOException | IllegalStateException ex) {
                dead.add(emitter);
            }
        }
        if (!dead.isEmpty()) {
            emitters.removeAll(dead);
        }
    }

    private String computeCanonicalCreatePayloadSha256(
            String flagKey,
            String description,
            boolean enabled,
            double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("flagKey", flagKey);
        canonical.put("description", description);
        canonical.put("enabled", enabled);
        canonical.put("rolloutPercentage", rolloutPercentage);
        canonical.put("targetingRules", new TreeMap<>(targetingRules));
        canonical.put("variants", variants);
        canonical.put("salt", salt);
        try {
            String json = objectMapper.writeValueAsString(canonical);
            return sha256Hex(json);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize canonical create payload", ex);
        }
    }

    private static String validateFlagKey(String flagKey) {
        if (flagKey == null || !FLAG_KEY_PATTERN.matcher(flagKey.trim()).matches()) {
            throw new ValidationException(
                    "flagKey must be 2-128 characters matching [a-zA-Z0-9._-]");
        }
        return flagKey.trim();
    }

    private static double validateRolloutPercentage(double rolloutPercentage) {
        if (!Double.isFinite(rolloutPercentage)
                || rolloutPercentage < 0.0
                || rolloutPercentage > 100.0) {
            throw new ValidationException("rolloutPercentage must be between 0.0 and 100.0");
        }
        return rolloutPercentage;
    }

    private static Map<String, String> sanitizeStringMap(Map<String, String> input) {
        if (input == null || input.isEmpty()) {
            return Map.of();
        }
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : input.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                clean.put(entry.getKey().trim(), entry.getValue().trim());
            }
        }
        return Map.copyOf(clean);
    }

    private static List<String> sanitizeVariants(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of("on");
        }
        List<String> clean = new ArrayList<>();
        for (String v : input) {
            if (v != null && !v.isBlank()) {
                clean.add(v.trim());
            }
        }
        return clean.isEmpty() ? List.of("on") : List.copyOf(clean);
    }

    private static byte[] sha256Bytes(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String sha256Hex(String value) {
        byte[] digest = sha256Bytes(value);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
