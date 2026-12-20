package stirling.software.SPDF.r22rebac;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.r22rebac.R22RebacModels.CheckPermissionRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacAuditTransition;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacDecisionRecord;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacTenantUsage;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacTuple;
import stirling.software.SPDF.r22rebac.R22RebacModels.ResolveIncidentRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.WriteTupleRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service implementing R22 Authzed ReBAC relation graph evaluation, strict tenant
 * isolation, per-tenant adaptive token-bucket rate limiting, SHA-256 audit hash chaining,
 * HMAC-SHA256 ZedToken issuance/verification, and per-tenant [SES-2] degraded-mode fallback.
 */
@Service
public class R22RebacService {

    public static final String EVENT_TYPE = "com.signet.r43.r22_authzed_rebac_tenant_isolation.v1";
    public static final String GENESIS_CHECKSUM =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private static final String HMAC_ALG = "HmacSHA256";
    private static final String ZED_PREFIX = "r22zed_v1";
    private static final Duration ZED_TTL = Duration.ofMinutes(15);
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private static final Set<String> VALID_RELATIONS = Set.of("owner", "editor", "viewer");
    private static final Set<String> RESOLVE_STATES = Set.of("RESOLVED", "ESCALATED", "SUPPRESSED");
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z0-9._:/-]{1,128}$");

    private final R22RebacRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] signingKey;
    private final int bucketCapacity;
    private final double refillTokensPerSecond;
    private final Clock clock;

    private final ConcurrentHashMap<String, Set<RebacTuple>> tuplesByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<RebacTuple>> cachedTuplesByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> tupleRevisionByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TenantTokenBucket> bucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TenantUsageCounters> usageByTenant =
            new ConcurrentHashMap<>();
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();

    @Autowired
    public R22RebacService(
            R22RebacRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r22rebac.hmac-secret:}") String configuredSecret,
            @Value("${stirling.r22rebac.bucket-capacity:20}") int bucketCapacity,
            @Value("${stirling.r22rebac.refill-tokens-per-second:5.0}")
                    double refillTokensPerSecond) {
        this(
                repository,
                objectMapper,
                resolveSecretBytes(configuredSecret),
                bucketCapacity,
                refillTokensPerSecond,
                Clock.systemUTC());
    }

    public R22RebacService(
            R22RebacRepository repository,
            ObjectMapper objectMapper,
            byte[] signingKey,
            int bucketCapacity,
            double refillTokensPerSecond,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (signingKey == null || signingKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 signing key must be at least 32 bytes");
        }
        if (bucketCapacity < 1) {
            throw new IllegalArgumentException("bucketCapacity must be at least 1");
        }
        if (refillTokensPerSecond < 0.0) {
            throw new IllegalArgumentException("refillTokensPerSecond must be non-negative");
        }
        this.signingKey = signingKey.clone();
        this.bucketCapacity = bucketCapacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public TupleWriteResult writeTuple(String tenantId, String actorId, WriteTupleRequest request) {
        String cleanTenant = requireValidTenant(tenantId);
        if (request == null) {
            throw new BadRequestException("Tuple write payload is required");
        }
        if (degradedTenants.contains(cleanTenant)) {
            throw new ServiceDegradedException(
                    "Tenant "
                            + cleanTenant
                            + " is in [SES-2] read-only degraded mode; tuple mutations are blocked");
        }

        String objectType = validateIdentifier(request.objectType(), "objectType");
        String objectId = validateIdentifier(request.objectId(), "objectId");
        String relation = validateRelation(request.relation());
        String subjectId = validateIdentifier(request.subjectId(), "subjectId");

        consumeRateLimitToken(cleanTenant);

        Instant now = clock.instant();
        RebacTuple tuple =
                new RebacTuple(cleanTenant, objectType, objectId, relation, subjectId, now);

        Set<RebacTuple> tenantTuples =
                tuplesByTenant.computeIfAbsent(cleanTenant, k -> ConcurrentHashMap.newKeySet());
        tenantTuples.removeIf(
                existing ->
                        existing.objectType().equals(objectType)
                                && existing.objectId().equals(objectId)
                                && existing.relation().equals(relation)
                                && existing.subjectId().equals(subjectId));
        tenantTuples.add(tuple);

        cachedTuplesByTenant.put(cleanTenant, Set.copyOf(tenantTuples));
        long revision =
                tupleRevisionByTenant
                        .computeIfAbsent(cleanTenant, k -> new AtomicLong(0L))
                        .incrementAndGet();
        String zedToken = issueZedToken(cleanTenant, revision);
        return new TupleWriteResult(tuple, zedToken, revision, actorId);
    }

    public CheckEvaluationResult evaluateCheck(
            String tenantId, String actorId, CheckPermissionRequest request) {
        long startNanos = System.nanoTime();
        String cleanTenant = requireValidTenant(tenantId);
        if (request == null) {
            throw new BadRequestException("Permission check payload is required");
        }

        String idempotencyKey = validateIdempotencyKey(request.idempotencyKey());
        String objectType = validateIdentifier(request.objectType(), "objectType");
        String objectId = validateIdentifier(request.objectId(), "objectId");
        String relation = validateRelation(request.relation());
        String subjectId = validateIdentifier(request.subjectId(), "subjectId");

        if (request.zedToken() != null && !request.zedToken().isBlank()) {
            if (!verifyZedToken(request.zedToken(), cleanTenant)) {
                throw new ForbiddenTenantException(
                        "Provided ZedToken signature or tenant binding is invalid");
            }
        }

        String payloadSha256 =
                sha256Hex(
                        cleanTenant
                                + "|"
                                + objectType
                                + "|"
                                + objectId
                                + "|"
                                + relation
                                + "|"
                                + subjectId);

        Optional<RebacDecisionRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(cleanTenant, idempotencyKey);
        if (existingOpt.isPresent()) {
            RebacDecisionRecord existing = existingOpt.get();
            if (!existing.payloadSha256().equals(payloadSha256)) {
                throw new ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a divergent request payload");
            }
            return new CheckEvaluationResult(existing, true);
        }

        int tokensRemaining = consumeRateLimitToken(cleanTenant);

        boolean degraded = degradedTenants.contains(cleanTenant);
        boolean allowed =
                evaluateRelationGraph(
                        cleanTenant, objectType, objectId, relation, subjectId, degraded);

        long revision =
                tupleRevisionByTenant.computeIfAbsent(cleanTenant, k -> new AtomicLong(0L)).get();
        String issuedZedToken = issueZedToken(cleanTenant, revision);

        Instant now = clock.instant();
        String recordId = "rebac_" + UUID.randomUUID().toString().replace("-", "");
        String auditId = "aud_" + UUID.randomUUID().toString().replace("-", "");
        String initialState = "OPEN";
        String reason =
                degraded
                        ? "SES-2 read-only cached-tuple evaluation: "
                                + (allowed ? "ALLOWED" : "DENIED")
                        : "Live ReBAC graph evaluation: " + (allowed ? "ALLOWED" : "DENIED");
        String entryChecksum =
                computeAuditChecksum(
                        GENESIS_CHECKSUM,
                        recordId,
                        cleanTenant,
                        "NONE",
                        initialState,
                        actorId,
                        EVENT_TYPE,
                        reason,
                        now);

        RebacAuditTransition initialAudit =
                new RebacAuditTransition(
                        auditId,
                        recordId,
                        cleanTenant,
                        "NONE",
                        initialState,
                        actorId,
                        EVENT_TYPE,
                        reason,
                        GENESIS_CHECKSUM,
                        entryChecksum,
                        now);

        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        RebacDecisionRecord record =
                new RebacDecisionRecord(
                        recordId,
                        cleanTenant,
                        idempotencyKey,
                        payloadSha256,
                        initialState,
                        1L,
                        objectType,
                        objectId,
                        relation,
                        subjectId,
                        allowed,
                        issuedZedToken,
                        tokensRemaining,
                        entryChecksum,
                        degraded,
                        latencyMs,
                        now,
                        now,
                        List.of(initialAudit));

        try {
            RebacDecisionRecord saved = repository.saveNew(record, initialAudit);
            TenantUsageCounters counters =
                    usageByTenant.computeIfAbsent(cleanTenant, k -> new TenantUsageCounters());
            counters.totalChecks.incrementAndGet();
            if (allowed) {
                counters.allowedChecks.incrementAndGet();
            } else {
                counters.deniedChecks.incrementAndGet();
            }
            return new CheckEvaluationResult(saved, false);
        } catch (R22RebacRepository.DuplicateIdempotencyKeyException ex) {
            Optional<RebacDecisionRecord> raceRecord =
                    repository.findByTenantAndIdempotencyKey(cleanTenant, idempotencyKey);
            if (raceRecord.isPresent() && raceRecord.get().payloadSha256().equals(payloadSha256)) {
                return new CheckEvaluationResult(raceRecord.get(), true);
            }
            throw new ConflictException(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency key already used with a divergent request payload");
        }
    }

    public RebacDecisionRecord getCheck(String tenantId, String id) {
        String cleanTenant = requireValidTenant(tenantId);
        RebacDecisionRecord record = requireOwnedRecord(cleanTenant, id);
        return record;
    }

    public RebacDecisionRecord resolveCheck(
            String tenantId, String actorId, String id, ResolveIncidentRequest request) {
        String cleanTenant = requireValidTenant(tenantId);
        if (request == null) {
            throw new BadRequestException("Resolve payload is required");
        }
        if (request.expectedVersion() < 1L) {
            throw new BadRequestException("expectedVersion must be >= 1");
        }
        String targetState =
                request.state() == null
                        ? "RESOLVED"
                        : request.state().trim().toUpperCase(Locale.ROOT);
        if (!RESOLVE_STATES.contains(targetState)) {
            throw new BadRequestException(
                    "Invalid target state; allowed values: " + RESOLVE_STATES);
        }

        RebacDecisionRecord existing = requireOwnedRecord(cleanTenant, id);
        if (existing.version() != request.expectedVersion()) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale expectedVersion "
                            + request.expectedVersion()
                            + "; current version is "
                            + existing.version());
        }

        Instant now = clock.instant();
        String auditId = "aud_" + UUID.randomUUID().toString().replace("-", "");
        String reason =
                request.resolutionNote() == null || request.resolutionNote().isBlank()
                        ? "State transitioned to " + targetState
                        : request.resolutionNote().trim();
        String nextChecksum =
                computeAuditChecksum(
                        existing.auditChecksum(),
                        existing.id(),
                        cleanTenant,
                        existing.state(),
                        targetState,
                        actorId,
                        EVENT_TYPE,
                        reason,
                        now);

        RebacAuditTransition transition =
                new RebacAuditTransition(
                        auditId,
                        existing.id(),
                        cleanTenant,
                        existing.state(),
                        targetState,
                        actorId,
                        EVENT_TYPE,
                        reason,
                        existing.auditChecksum(),
                        nextChecksum,
                        now);

        RebacDecisionRecord updated =
                new RebacDecisionRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.payloadSha256(),
                        targetState,
                        existing.version() + 1L,
                        existing.objectType(),
                        existing.objectId(),
                        existing.relation(),
                        existing.subjectId(),
                        existing.allowed(),
                        existing.zedToken(),
                        existing.tokensRemaining(),
                        nextChecksum,
                        existing.degradedFallbackUsed(),
                        existing.latencyMs(),
                        existing.createdAt(),
                        now,
                        existing.auditTrail());

        try {
            RebacDecisionRecord saved =
                    repository.updateWithOptimisticLock(
                            updated, request.expectedVersion(), transition);
            usageByTenant
                    .computeIfAbsent(cleanTenant, k -> new TenantUsageCounters())
                    .resolvedRecords
                    .incrementAndGet();
            return saved;
        } catch (R22RebacRepository.OptimisticLockConflictException ex) {
            throw new ConflictException("OPTIMISTIC_LOCK_CONFLICT", ex.getMessage());
        }
    }

    public void deleteCheck(String tenantId, String id) {
        String cleanTenant = requireValidTenant(tenantId);
        requireOwnedRecord(cleanTenant, id);
        boolean deleted = repository.deleteCascade(id, cleanTenant);
        if (!deleted) {
            throw new NotFoundException("ReBAC decision record not found: " + id);
        }
        usageByTenant
                .computeIfAbsent(cleanTenant, k -> new TenantUsageCounters())
                .deletedRecords
                .incrementAndGet();
    }

    public RebacTenantUsage getTenantUsage(String tenantId) {
        String cleanTenant = requireValidTenant(tenantId);
        TenantUsageCounters counters =
                usageByTenant.computeIfAbsent(cleanTenant, k -> new TenantUsageCounters());
        int activeTuples = tuplesByTenant.getOrDefault(cleanTenant, Set.of()).size();
        int tokensRemaining = peekRemainingTokens(cleanTenant);
        boolean degraded = degradedTenants.contains(cleanTenant);
        return new RebacTenantUsage(
                cleanTenant,
                counters.totalChecks.get(),
                counters.allowedChecks.get(),
                counters.deniedChecks.get(),
                activeTuples,
                counters.resolvedRecords.get(),
                counters.deletedRecords.get(),
                tokensRemaining,
                bucketCapacity,
                degraded,
                clock.instant());
    }

    public boolean setDegradedMode(String tenantId, boolean enabled) {
        String cleanTenant = requireValidTenant(tenantId);
        if (enabled) {
            Set<RebacTuple> live = tuplesByTenant.get(cleanTenant);
            if (live != null) {
                cachedTuplesByTenant.put(cleanTenant, Set.copyOf(live));
            }
            degradedTenants.add(cleanTenant);
        } else {
            degradedTenants.remove(cleanTenant);
        }
        return degradedTenants.contains(cleanTenant);
    }

    public boolean isDegradedMode(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId.trim());
    }

    public String issueZedToken(String tenantId, long revision) {
        Instant now = clock.instant();
        Instant exp = now.plus(ZED_TTL);
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("tid", tenantId);
        claims.put("rev", revision);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", exp.getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        try {
            byte[] payloadBytes = objectMapper.writeValueAsBytes(claims);
            String payloadB64 = B64_ENC.encodeToString(payloadBytes);
            String signingInput = ZED_PREFIX + "." + payloadB64;
            byte[] mac = computeHmac(signingInput);
            return signingInput + "." + B64_ENC.encodeToString(mac);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize ZedToken claims", ex);
        }
    }

    public boolean verifyZedToken(String zedToken, String expectedTenantId) {
        if (zedToken == null || zedToken.isBlank() || expectedTenantId == null) {
            return false;
        }
        String[] parts = zedToken.trim().split("\\.");
        if (parts.length != 3 || !ZED_PREFIX.equals(parts[0])) {
            return false;
        }
        try {
            byte[] providedMac = B64_DEC.decode(parts[2]);
            byte[] expectedMac = computeHmac(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(providedMac, expectedMac)) {
                return false;
            }
            byte[] payloadBytes = B64_DEC.decode(parts[1]);
            JsonNode claims = objectMapper.readTree(payloadBytes);
            String tid = claims.path("tid").asString("");
            long exp = claims.path("exp").asLong(0L);
            return expectedTenantId.equals(tid) && exp > clock.instant().getEpochSecond();
        } catch (IllegalArgumentException | JacksonException ex) {
            return false;
        }
    }

    public boolean verifyAuditChain(List<RebacAuditTransition> trail) {
        if (trail == null || trail.isEmpty()) {
            return false;
        }
        String expectedPrev = GENESIS_CHECKSUM;
        for (RebacAuditTransition entry : trail) {
            if (!MessageDigest.isEqual(
                    expectedPrev.getBytes(StandardCharsets.UTF_8),
                    entry.previousChecksum().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            String recomputed =
                    computeAuditChecksum(
                            entry.previousChecksum(),
                            entry.incidentId(),
                            entry.tenantId(),
                            entry.fromState(),
                            entry.toState(),
                            entry.actorId(),
                            entry.eventType(),
                            entry.reason(),
                            entry.occurredAt());
            if (!MessageDigest.isEqual(
                    recomputed.getBytes(StandardCharsets.UTF_8),
                    entry.entryChecksum().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            expectedPrev = entry.entryChecksum();
        }
        return true;
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private boolean evaluateRelationGraph(
            String tenantId,
            String objectType,
            String objectId,
            String requestedRelation,
            String subjectId,
            boolean degraded) {
        Set<RebacTuple> sourceTuples =
                degraded
                        ? cachedTuplesByTenant.getOrDefault(tenantId, Set.of())
                        : tuplesByTenant.getOrDefault(tenantId, Set.of());
        for (RebacTuple tuple : sourceTuples) {
            if (!tuple.tenantId().equals(tenantId)) {
                continue;
            }
            if (tuple.objectType().equals(objectType)
                    && tuple.objectId().equals(objectId)
                    && tuple.subjectId().equals(subjectId)
                    && relationImplies(tuple.relation(), requestedRelation)) {
                return true;
            }
        }
        return false;
    }

    private static boolean relationImplies(String grantedRelation, String requestedRelation) {
        if ("owner".equals(grantedRelation)) {
            return "owner".equals(requestedRelation)
                    || "editor".equals(requestedRelation)
                    || "viewer".equals(requestedRelation);
        }
        if ("editor".equals(grantedRelation)) {
            return "editor".equals(requestedRelation) || "viewer".equals(requestedRelation);
        }
        return "viewer".equals(grantedRelation) && "viewer".equals(requestedRelation);
    }

    private RebacDecisionRecord requireOwnedRecord(String tenantId, String id) {
        if (id == null || id.isBlank()) {
            throw new BadRequestException("Record id must not be blank");
        }
        Optional<RebacDecisionRecord> found = repository.findById(id.trim());
        if (found.isEmpty()) {
            throw new NotFoundException("ReBAC decision record not found: " + id);
        }
        RebacDecisionRecord record = found.get();
        if (!record.tenantId().equals(tenantId)) {
            throw new ForbiddenTenantException(
                    "Cross-tenant access denied for ReBAC decision record");
        }
        return record;
    }

    private int consumeRateLimitToken(String tenantId) {
        TenantTokenBucket bucket =
                bucketsByTenant.computeIfAbsent(
                        tenantId,
                        k ->
                                new TenantTokenBucket(
                                        bucketCapacity, refillTokensPerSecond, clock.millis()));
        return bucket.tryConsume(clock.millis());
    }

    private int peekRemainingTokens(String tenantId) {
        TenantTokenBucket bucket = bucketsByTenant.get(tenantId);
        if (bucket == null) {
            return bucketCapacity;
        }
        return bucket.peekTokens(clock.millis());
    }

    private byte[] computeHmac(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(signingKey, HMAC_ALG));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String computeAuditChecksum(
            String previousChecksum,
            String incidentId,
            String tenantId,
            String fromState,
            String toState,
            String actorId,
            String eventType,
            String reason,
            Instant occurredAt) {
        String canonical =
                String.join(
                        "|",
                        previousChecksum,
                        incidentId,
                        tenantId,
                        fromState == null ? "" : fromState,
                        toState,
                        actorId,
                        eventType,
                        reason == null ? "" : reason,
                        Long.toString(occurredAt.toEpochMilli()));
        return sha256Hex(canonical);
    }

    private static String requireValidTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new ForbiddenTenantException("Authenticated tenantId is required");
        }
        return tenantId.trim();
    }

    private static String validateIdentifier(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new BadRequestException(fieldName + " contains invalid characters");
        }
        return trimmed;
    }

    private static String validateRelation(String relation) {
        if (relation == null || relation.isBlank()) {
            throw new BadRequestException("relation must not be blank");
        }
        String normalized = relation.trim().toLowerCase(Locale.ROOT);
        if (!VALID_RELATIONS.contains(normalized)) {
            throw new BadRequestException(
                    "Invalid relation '" + relation + "'; allowed: owner, editor, viewer");
        }
        return normalized;
    }

    private static String validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > 128) {
            throw new BadRequestException(
                    "idempotencyKey must be non-blank and at most 128 characters");
        }
        return key.trim();
    }

    private static byte[] resolveSecretBytes(String configuredSecret) {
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

    private static final class TenantTokenBucket {
        private final int capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillMillis;

        private TenantTokenBucket(int capacity, double refillPerSecond, long nowMillis) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillMillis = nowMillis;
        }

        synchronized int tryConsume(long nowMillis) {
            refill(nowMillis);
            if (tokens < 1.0) {
                long retryAfterSeconds =
                        refillPerSecond <= 0.0
                                ? 60L
                                : Math.max(1L, (long) Math.ceil((1.0 - tokens) / refillPerSecond));
                throw new RateLimitExceededException(
                        "Per-tenant ReBAC token bucket exhausted", retryAfterSeconds);
            }
            tokens -= 1.0;
            return (int) Math.floor(tokens);
        }

        synchronized int peekTokens(long nowMillis) {
            refill(nowMillis);
            return (int) Math.floor(tokens);
        }

        private void refill(long nowMillis) {
            if (nowMillis <= lastRefillMillis) {
                return;
            }
            double elapsedSeconds = (nowMillis - lastRefillMillis) / 1000.0;
            tokens = Math.min(capacity, tokens + (elapsedSeconds * refillPerSecond));
            lastRefillMillis = nowMillis;
        }
    }

    private static final class TenantUsageCounters {
        private final AtomicLong totalChecks = new AtomicLong(0L);
        private final AtomicLong allowedChecks = new AtomicLong(0L);
        private final AtomicLong deniedChecks = new AtomicLong(0L);
        private final AtomicLong resolvedRecords = new AtomicLong(0L);
        private final AtomicLong deletedRecords = new AtomicLong(0L);
    }

    public record TupleWriteResult(
            RebacTuple tuple, String zedToken, long revision, String actorId) {}

    public record CheckEvaluationResult(RebacDecisionRecord record, boolean replayed) {}

    public static final class BadRequestException extends RuntimeException {
        public BadRequestException(String message) {
            super(message);
        }
    }

    public static final class ForbiddenTenantException extends RuntimeException {
        public ForbiddenTenantException(String message) {
            super(message);
        }
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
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

    public static final class RateLimitExceededException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitExceededException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    public static final class ServiceDegradedException extends RuntimeException {
        public ServiceDegradedException(String message) {
            super(message);
        }
    }
}
