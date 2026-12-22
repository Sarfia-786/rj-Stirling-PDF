package stirling.software.SPDF.r16sdk;

import java.security.SecureRandom;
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
import stirling.software.SPDF.r16sdk.R16SdkModels.CreateSdkGrantRequest;
import stirling.software.SPDF.r16sdk.R16SdkModels.FrozenContractDescriptor;
import stirling.software.SPDF.r16sdk.R16SdkModels.GrantAuditEventRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.RevokeSdkGrantRequest;
import stirling.software.SPDF.r16sdk.R16SdkModels.SdkApiKeyGrantRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.SdkGrantIssuanceResult;
import stirling.software.SPDF.r16sdk.R16SdkModels.UsageLedgerRecord;
import stirling.software.SPDF.r16sdk.R16SdkRepository.UpsertResult;

/**
 * Production domain service for R43-F16 Frozen v1.0 OpenAPI/gRPC & Typed Client SDKs: schema-first
 * frozen contract pinning (SHA-256), CSPRNG API-key grant issuance storing SHA-256 hash only,
 * constant-time grant verification, revocation, and per-tenant rate limiting.
 */
@Service
public class R16SdkService {

    public static final String EVENT_TYPE =
            "com.signet.r43.frozen_v1_0_openapi_grpc_typed_client_sdks.v1";
    private static final Set<String> ALLOWED_LANGUAGES =
            Set.of("typescript", "python", "java", "go", "csharp");
    private static final String FROZEN_API_VERSION = "v1.0";
    private static final String FROZEN_CONTRACT_SPEC =
            "openapi:3.1.0|grpc:stirling.pdf.v1|frozen:true|ops:pdf.merge,pdf.split,pdf.ocr,pdf.sign,pdf.redact";
    private static final String FROZEN_CONTRACT_SHA256 =
            PlatformTokenCodec.sha256Hex(FROZEN_CONTRACT_SPEC);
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

    private final R16SdkRepository repository;
    private final Clock clock;
    private final int bucketCapacity;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, TokenBucket> tenantBuckets = new ConcurrentHashMap<>();

    @Autowired
    public R16SdkService(R16SdkRepository repository) {
        this(repository, Clock.systemUTC(), DEFAULT_BUCKET_CAPACITY);
    }

    public R16SdkService(R16SdkRepository repository, Clock clock, int bucketCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
    }

    public FrozenContractDescriptor getFrozenContract() {
        return new FrozenContractDescriptor(
                FROZEN_API_VERSION,
                "3.1.0",
                "stirling.pdf.v1",
                List.of("typescript", "python", "java", "go", "csharp"),
                FROZEN_CONTRACT_SHA256);
    }

    public SdkGrantIssuanceResult createGrant(
            String tenantId, String principalId, String idempotencyKey, CreateSdkGrantRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        validateCreateRequest(req);

        String effectiveIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto_" + UUID.randomUUID()
                        : idempotencyKey.trim();

        List<String> normalizedScopes =
                req.scopes().stream()
                        .filter(s -> s != null && !s.isBlank())
                        .map(String::trim)
                        .sorted()
                        .distinct()
                        .toList();
        if (normalizedScopes.isEmpty()) {
            throw new IllegalArgumentException("At least one non-blank scope is required");
        }

        String canonicalPayload =
                String.join(
                        "|",
                        req.clientName().trim(),
                        req.sdkLanguage().trim().toLowerCase(),
                        req.apiVersion().trim(),
                        String.join(",", normalizedScopes),
                        Integer.toString(req.ttlDays()));
        String payloadSha256 = PlatformTokenCodec.sha256Hex(canonicalPayload);

        byte[] randomBytes = new byte[24];
        secureRandom.nextBytes(randomBytes);
        String rawGrantKey =
                "spdf_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String keyHash = PlatformTokenCodec.sha256Hex(rawGrantKey);

        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofDays(req.ttlDays()));
        String id = "sdk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        SdkApiKeyGrantRecord candidate =
                new SdkApiKeyGrantRecord(
                        id,
                        tenantId,
                        effectiveIdemKey,
                        req.clientName().trim(),
                        req.sdkLanguage().trim().toLowerCase(),
                        req.apiVersion().trim(),
                        FROZEN_CONTRACT_SHA256,
                        keyHash,
                        normalizedScopes,
                        "ACTIVE",
                        null,
                        expiresAt,
                        payloadSha256,
                        1L,
                        principalId,
                        now,
                        now);

        GrantAuditEventRecord event =
                new GrantAuditEventRecord(
                        "gev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        id,
                        tenantId,
                        "ISSUED",
                        principalId,
                        "Issued frozen v1.0 SDK grant for " + candidate.sdkLanguage(),
                        now);

        UpsertResult result = repository.insertIdempotent(candidate, event);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        result.created() ? "ISSUE_SDK_GRANT" : "REPLAY_SDK_GRANT",
                        result.record().id(),
                        latencyMs,
                        result.created() ? 201 : 200,
                        now));
        return new SdkGrantIssuanceResult(
                result.record(), result.created() ? rawGrantKey : null, result.created());
    }

    public boolean verifyGrantKey(String tenantId, String principalId, String rawGrantKey) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (rawGrantKey == null || rawGrantKey.isBlank()) {
            return false;
        }
        String hash = PlatformTokenCodec.sha256Hex(rawGrantKey.trim());
        Optional<SdkApiKeyGrantRecord> found = repository.findByKeyHashAndTenant(hash, tenantId);
        boolean valid =
                found.isPresent()
                        && "ACTIVE".equals(found.get().status())
                        && found.get().expiresAt().isAfter(clock.instant());
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "VERIFY_SDK_GRANT",
                        found.map(SdkApiKeyGrantRecord::id).orElse("unknown"),
                        latencyMs,
                        valid ? 200 : 401,
                        clock.instant()));
        return valid;
    }

    public Optional<SdkApiKeyGrantRecord> revokeGrant(
            String id, String tenantId, String principalId, RevokeSdkGrantRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }
        Optional<SdkApiKeyGrantRecord> existingOpt = repository.findByIdAndTenant(id, tenantId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        SdkApiKeyGrantRecord existing = existingOpt.get();
        if ("REVOKED".equals(existing.status())) {
            throw new IllegalStateException("ALREADY_REVOKED");
        }
        Instant now = clock.instant();
        String reason =
                (req.reason() == null || req.reason().isBlank())
                        ? "Revoked by operator"
                        : req.reason().trim();
        SdkApiKeyGrantRecord updated =
                new SdkApiKeyGrantRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.clientName(),
                        existing.sdkLanguage(),
                        existing.apiVersion(),
                        existing.contractSha256(),
                        existing.grantKeyHashSha256(),
                        existing.scopes(),
                        "REVOKED",
                        reason,
                        existing.expiresAt(),
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);
        GrantAuditEventRecord event =
                new GrantAuditEventRecord(
                        "gev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        existing.id(),
                        tenantId,
                        "REVOKED",
                        principalId,
                        reason,
                        now);
        Optional<SdkApiKeyGrantRecord> saved =
                repository.updateOptimistic(updated, req.expectedVersion(), event);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "REVOKE_SDK_GRANT",
                        id,
                        latencyMs,
                        saved.isPresent() ? 200 : 404,
                        now));
        return saved;
    }

    public List<SdkApiKeyGrantRecord> listGrants(String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        List<SdkApiKeyGrantRecord> items = repository.listByTenant(tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "LIST_SDK_GRANTS",
                        tenantId,
                        latencyMs,
                        200,
                        clock.instant()));
        return items;
    }

    public Optional<SdkApiKeyGrantRecord> getGrant(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        Optional<SdkApiKeyGrantRecord> found = repository.findByIdAndTenant(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "GET_SDK_GRANT",
                        id,
                        latencyMs,
                        found.isPresent() ? 200 : 404,
                        clock.instant()));
        return found;
    }

    public boolean deleteGrant(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "DELETE_SDK_GRANT",
                        id,
                        latencyMs,
                        deleted ? 200 : 404,
                        clock.instant()));
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        return repository.listUsageByTenant(tenantId);
    }

    public Map<String, Object> buildCloudEventEnvelope(SdkApiKeyGrantRecord record) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("type", EVENT_TYPE);
        envelope.put("id", "evt_" + record.id());
        envelope.put("source", "/rj-stirling-pdf/sdk-v1/" + record.tenantId());
        envelope.put("subject", record.clientName());
        envelope.put("time", record.updatedAt().toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("data", record);
        return envelope;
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
                throw new RateLimitExceededException("Tenant SDK grant rate limit exceeded");
            }
            bucket.tokens -= 1.0;
        }
    }

    private static void validateCreateRequest(CreateSdkGrantRequest req) {
        if (req == null || req.clientName() == null || req.clientName().isBlank()) {
            throw new IllegalArgumentException("clientName is required");
        }
        if (req.sdkLanguage() == null
                || !ALLOWED_LANGUAGES.contains(req.sdkLanguage().trim().toLowerCase())) {
            throw new IllegalArgumentException("Unsupported sdkLanguage: " + req.sdkLanguage());
        }
        if (req.apiVersion() == null || !FROZEN_API_VERSION.equals(req.apiVersion().trim())) {
            throw new IllegalArgumentException(
                    "Only frozen API contract version " + FROZEN_API_VERSION + " is supported");
        }
        if (req.scopes() == null || req.scopes().isEmpty()) {
            throw new IllegalArgumentException("scopes must not be empty");
        }
        if (req.ttlDays() < 1 || req.ttlDays() > 365) {
            throw new IllegalArgumentException("ttlDays must be between 1 and 365");
        }
    }
}
