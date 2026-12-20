package stirling.software.SPDF.r23analytics;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.CreateScheduleRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.MintEmbedTokenRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.MintedEmbedToken;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.ReportScheduleRecord;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.UpdateScheduleRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.UsageLedgerRecord;
import stirling.software.SPDF.r23analytics.R23AnalyticsRepository.UpsertResult;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Production domain service for R43-F23 R37 Embedded Analytics & Executive Dashboards: real RS256
 * (SHA256withRSA) short-lived embed JWT minting and constant-time verification, schedule CRUD,
 * per-tenant rate limiting, and immutable usage ledger.
 */
@Service
public class R23AnalyticsService {

    public static final String EVENT_TYPE =
            "com.signet.r43.r37_embedded_analytics_executive_dashboards.v1";
    private static final Set<String> ALLOWED_STATUSES = Set.of("ACTIVE", "PAUSED");
    private static final int DEFAULT_BUCKET_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SEC = 10.0;

    public static final class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException(String message) {
            super(message);
        }
    }

    private static final class TokenBucket {
        double tokens;
        Instant lastRefill;

        TokenBucket(double tokens, Instant lastRefill) {
            this.tokens = tokens;
            this.lastRefill = lastRefill;
        }
    }

    private final R23AnalyticsRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int bucketCapacity;
    private final KeyPair rsaKeyPair;
    private final Map<String, TokenBucket> tenantBuckets = new ConcurrentHashMap<>();

    @Autowired
    public R23AnalyticsService(R23AnalyticsRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, Clock.systemUTC(), DEFAULT_BUCKET_CAPACITY);
    }

    public R23AnalyticsService(
            R23AnalyticsRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int bucketCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            this.rsaKeyPair = gen.generateKeyPair();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to initialize RS256 signing keypair", ex);
        }
    }

    public UpsertResult createSchedule(
            String tenantId, String principalId, String idempotencyKey, CreateScheduleRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        validateCreate(req);

        String effectiveIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto_" + UUID.randomUUID()
                        : idempotencyKey.trim();

        String canonicalPayload =
                String.join(
                        "|",
                        req.dashboardKey().trim(),
                        req.title().trim(),
                        req.cronSchedule().trim(),
                        Integer.toString(req.widgetCount()),
                        Integer.toString(req.ttlMinutes()));
        String payloadSha256 = PlatformTokenCodec.sha256Hex(canonicalPayload);

        Instant now = clock.instant();
        String id = "rpt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        ReportScheduleRecord candidate =
                new ReportScheduleRecord(
                        id,
                        tenantId,
                        effectiveIdemKey,
                        req.dashboardKey().trim(),
                        req.title().trim(),
                        req.cronSchedule().trim(),
                        req.widgetCount(),
                        req.ttlMinutes(),
                        "ACTIVE",
                        null,
                        payloadSha256,
                        1L,
                        principalId,
                        now,
                        now);

        UpsertResult result = repository.insertIdempotent(candidate);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        result.created() ? "CREATE_REPORT_SCHEDULE" : "REPLAY_REPORT_SCHEDULE",
                        result.record().id(),
                        latencyMs,
                        result.created() ? 201 : 200,
                        now));
        return result;
    }

    public Optional<MintedEmbedToken> mintEmbedJwt(
            String scheduleId, String tenantId, String principalId, MintEmbedTokenRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.subjectId() == null || req.subjectId().isBlank()) {
            throw new IllegalArgumentException("subjectId is required");
        }
        int ttl = req.ttlMinutes() <= 0 ? 15 : req.ttlMinutes();
        if (ttl > 60) {
            throw new IllegalArgumentException("Embed JWT TTL must be <= 60 minutes");
        }
        Optional<ReportScheduleRecord> found = repository.findByIdAndTenant(scheduleId, tenantId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ReportScheduleRecord sched = found.get();
        Instant now = clock.instant();
        Instant exp = now.plus(Duration.ofMinutes(ttl));
        String jti = "emb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        String headerB64 =
                b64Url("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("jti", jti);
        claims.put("sub", req.subjectId().trim());
        claims.put("tid", tenantId);
        claims.put("dashboard", sched.dashboardKey());
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", exp.getEpochSecond());
        String payloadB64;
        try {
            payloadB64 = b64Url(objectMapper.writeValueAsBytes(claims));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize embed JWT claims", ex);
        }
        String signingInput = headerB64 + "." + payloadB64;
        String sigB64 = b64Url(signRs256(signingInput));
        String jwt = signingInput + "." + sigB64;

        ReportScheduleRecord updated =
                new ReportScheduleRecord(
                        sched.id(),
                        sched.tenantId(),
                        sched.idempotencyKey(),
                        sched.dashboardKey(),
                        sched.title(),
                        sched.cronSchedule(),
                        sched.widgetCount(),
                        sched.ttlMinutes(),
                        sched.status(),
                        jti,
                        sched.payloadSha256(),
                        sched.version() + 1L,
                        sched.createdBy(),
                        sched.createdAt(),
                        now);
        repository.updateOptimistic(updated, sched.version());

        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "MINT_EMBED_JWT",
                        scheduleId,
                        latencyMs,
                        200,
                        now));
        return Optional.of(
                new MintedEmbedToken(jti, scheduleId, tenantId, req.subjectId().trim(), jwt, exp));
    }

    public boolean verifyEmbedJwt(String jwt, String expectedTenantId) {
        if (jwt == null || jwt.isBlank()) {
            return false;
        }
        String[] parts = jwt.trim().split("\\.");
        if (parts.length != 3) {
            return false;
        }
        try {
            String signingInput = parts[0] + "." + parts[1];
            byte[] providedSig = Base64.getUrlDecoder().decode(parts[2]);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(rsaKeyPair.getPublic());
            verifier.update(signingInput.getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(providedSig)) {
                return false;
            }
            byte[] claimBytes = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = objectMapper.readTree(claimBytes);
            String tid = claims.path("tid").asString("");
            long exp = claims.path("exp").asLong(0L);
            return MessageDigest.isEqual(
                            tid.getBytes(StandardCharsets.UTF_8),
                            expectedTenantId.getBytes(StandardCharsets.UTF_8))
                    && exp > clock.instant().getEpochSecond();
        } catch (GeneralSecurityException | IllegalArgumentException | JacksonException ex) {
            return false;
        }
    }

    public Optional<ReportScheduleRecord> updateSchedule(
            String id, String tenantId, String principalId, UpdateScheduleRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }
        if (req.status() != null && !ALLOWED_STATUSES.contains(req.status().trim().toUpperCase())) {
            throw new IllegalArgumentException("status must be ACTIVE or PAUSED");
        }
        Optional<ReportScheduleRecord> existingOpt = repository.findByIdAndTenant(id, tenantId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        ReportScheduleRecord existing = existingOpt.get();
        Instant now = clock.instant();
        ReportScheduleRecord updated =
                new ReportScheduleRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.dashboardKey(),
                        existing.title(),
                        req.cronSchedule() == null || req.cronSchedule().isBlank()
                                ? existing.cronSchedule()
                                : req.cronSchedule().trim(),
                        existing.widgetCount(),
                        existing.ttlMinutes(),
                        req.status() == null || req.status().isBlank()
                                ? existing.status()
                                : req.status().trim().toUpperCase(),
                        existing.lastEmbedJti(),
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);
        Optional<ReportScheduleRecord> saved =
                repository.updateOptimistic(updated, req.expectedVersion());
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "UPDATE_REPORT_SCHEDULE",
                        id,
                        latencyMs,
                        saved.isPresent() ? 200 : 404,
                        now));
        return saved;
    }

    public List<ReportScheduleRecord> listSchedules(String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        List<ReportScheduleRecord> items = repository.listByTenant(tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "LIST_REPORT_SCHEDULES",
                        tenantId,
                        latencyMs,
                        200,
                        clock.instant()));
        return items;
    }

    public Optional<ReportScheduleRecord> getSchedule(
            String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        Optional<ReportScheduleRecord> found = repository.findByIdAndTenant(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "GET_REPORT_SCHEDULE",
                        id,
                        latencyMs,
                        found.isPresent() ? 200 : 404,
                        clock.instant()));
        return found;
    }

    public boolean deleteSchedule(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "DELETE_REPORT_SCHEDULE",
                        id,
                        latencyMs,
                        deleted ? 200 : 404,
                        clock.instant()));
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        return repository.listUsageByTenant(tenantId);
    }

    public Map<String, Object> buildCloudEventEnvelope(ReportScheduleRecord record) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("type", EVENT_TYPE);
        envelope.put("id", "evt_" + record.id());
        envelope.put("source", "/rj-stirling-pdf/analytics-bi/" + record.tenantId());
        envelope.put("subject", record.dashboardKey());
        envelope.put("time", record.updatedAt().toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("data", record);
        return envelope;
    }

    private byte[] signRs256(String signingInput) {
        try {
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initSign(rsaKeyPair.getPrivate());
            sig.update(signingInput.getBytes(StandardCharsets.UTF_8));
            return sig.sign();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("RS256 signing failed", ex);
        }
    }

    private static String b64Url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static void validateCreate(CreateScheduleRequest req) {
        if (req == null || req.dashboardKey() == null || req.dashboardKey().isBlank()) {
            throw new IllegalArgumentException("dashboardKey is required");
        }
        if (req.title() == null || req.title().isBlank()) {
            throw new IllegalArgumentException("title is required");
        }
        if (req.cronSchedule() == null || req.cronSchedule().isBlank()) {
            throw new IllegalArgumentException("cronSchedule is required");
        }
        if (req.widgetCount() < 1 || req.widgetCount() > 100) {
            throw new IllegalArgumentException("widgetCount must be between 1 and 100");
        }
        if (req.ttlMinutes() < 1 || req.ttlMinutes() > 60) {
            throw new IllegalArgumentException("ttlMinutes must be between 1 and 60");
        }
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        TokenBucket bucket =
                tenantBuckets.computeIfAbsent(tenantId, k -> new TokenBucket(bucketCapacity, now));
        synchronized (bucket) {
            double elapsedSec =
                    Math.max(0.0, Duration.between(bucket.lastRefill, now).toMillis() / 1000.0);
            bucket.tokens =
                    Math.min(bucketCapacity, bucket.tokens + (elapsedSec * DEFAULT_REFILL_PER_SEC));
            bucket.lastRefill = now;
            if (bucket.tokens < 1.0) {
                throw new RateLimitExceededException("Tenant analytics rate limit exceeded");
            }
            bucket.tokens -= 1.0;
        }
    }
}
