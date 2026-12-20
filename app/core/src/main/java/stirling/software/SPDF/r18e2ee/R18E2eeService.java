package stirling.software.SPDF.r18e2ee;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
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

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.CreateVaultEnvelopeRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.E2eeVaultRecord;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RebacCheckRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RebacDecisionResult;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RelationTupleInput;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RotateVaultKeyRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.UsageLedgerRecord;
import stirling.software.SPDF.r18e2ee.R18E2eeRepository.UpsertResult;

/**
 * Production domain service for R43-F18 R08 Zero-Knowledge E2EE Sensitive Vault Mode: strict
 * client-side AES-256-GCM envelope validation (12-byte IV, >=16-byte GCM auth tag, zero server
 * plaintext storage), Zanzibar ReBAC relationship graph evaluation (OWNER -> EDITOR -> VIEWER),
 * SHA-256 hash-chained audit ledger, and per-tenant rate limiting.
 */
@Service
public class R18E2eeService {

    public static final String EVENT_TYPE =
            "com.signet.r43.r08_zero_knowledge_e2ee_sensitive_vault_mode.v1";
    private static final Set<String> VALID_RELATIONS = Set.of("OWNER", "EDITOR", "VIEWER");
    private static final int AES_GCM_IV_BYTES = 12;
    private static final int AES_GCM_MIN_TAG_BYTES = 16;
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

    private final R18E2eeRepository repository;
    private final Clock clock;
    private final int bucketCapacity;
    private final Map<String, TokenBucket> tenantBuckets = new ConcurrentHashMap<>();

    @Autowired
    public R18E2eeService(R18E2eeRepository repository) {
        this(repository, Clock.systemUTC(), DEFAULT_BUCKET_CAPACITY);
    }

    public R18E2eeService(R18E2eeRepository repository, Clock clock, int bucketCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1, bucketCapacity);
    }

    /**
     * Utility helper for verifying/creating real AES-256-GCM envelopes in client & test harnesses.
     */
    public static byte[] encryptAes256Gcm(
            byte[] key32Bytes, byte[] iv12Bytes, byte[] plaintext, String aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(key32Bytes, "AES"),
                    new GCMParameterSpec(128, iv12Bytes));
            if (aad != null && !aad.isBlank()) {
                cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            }
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("AES-256-GCM encryption failed", ex);
        }
    }

    public UpsertResult storeEncryptedVault(
            String tenantId,
            String principalId,
            String idempotencyKey,
            CreateVaultEnvelopeRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        validateEnvelope(
                req.vaultName(), req.ciphertextB64(), req.ivB64(), req.keyFingerprintSha256());

        String aadTag =
                (req.aadTag() == null || req.aadTag().isBlank())
                        ? tenantId + ":" + req.vaultName().trim()
                        : req.aadTag().trim();
        List<RelationTupleInput> normalizedTuples =
                normalizeTuples(principalId, req.relationTuples());

        String effectiveIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto_" + UUID.randomUUID()
                        : idempotencyKey.trim();

        String ciphertextSha256 = PlatformTokenCodec.sha256Hex(req.ciphertextB64().trim());
        String canonicalPayload =
                String.join(
                        "|",
                        req.vaultName().trim(),
                        ciphertextSha256,
                        req.ivB64().trim(),
                        aadTag,
                        req.keyFingerprintSha256().trim().toLowerCase());
        String payloadSha256 = PlatformTokenCodec.sha256Hex(canonicalPayload);

        Instant now = clock.instant();
        String id = "vlt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String prevHash = repository.getLatestChainHash(tenantId);
        String entryHash =
                PlatformTokenCodec.sha256Hex(
                        prevHash + "|" + id + "|" + ciphertextSha256 + "|" + now.toEpochMilli());

        E2eeVaultRecord candidate =
                new E2eeVaultRecord(
                        id,
                        tenantId,
                        effectiveIdemKey,
                        req.vaultName().trim(),
                        req.ciphertextB64().trim(),
                        req.ivB64().trim(),
                        aadTag,
                        req.keyFingerprintSha256().trim().toLowerCase(),
                        ciphertextSha256,
                        prevHash,
                        entryHash,
                        normalizedTuples,
                        false,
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
                        result.created() ? "CREATE_E2EE_VAULT" : "REPLAY_E2EE_VAULT",
                        result.record().id(),
                        latencyMs,
                        result.created() ? 201 : 200,
                        now));
        return result;
    }

    public Optional<E2eeVaultRecord> rotateVaultCiphertext(
            String id, String tenantId, String principalId, RotateVaultKeyRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }
        Optional<E2eeVaultRecord> existingOpt = repository.findByIdAndTenant(id, tenantId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        E2eeVaultRecord existing = existingOpt.get();
        validateEnvelope(
                existing.vaultName(), req.ciphertextB64(), req.ivB64(), req.keyFingerprintSha256());

        Instant now = clock.instant();
        String newCiphertextSha = PlatformTokenCodec.sha256Hex(req.ciphertextB64().trim());
        String prevHash = repository.getLatestChainHash(tenantId);
        String entryHash =
                PlatformTokenCodec.sha256Hex(
                        prevHash
                                + "|"
                                + existing.id()
                                + "|"
                                + newCiphertextSha
                                + "|"
                                + now.toEpochMilli());

        E2eeVaultRecord updated =
                new E2eeVaultRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.vaultName(),
                        req.ciphertextB64().trim(),
                        req.ivB64().trim(),
                        existing.aadTag(),
                        req.keyFingerprintSha256().trim().toLowerCase(),
                        newCiphertextSha,
                        prevHash,
                        entryHash,
                        existing.relationTuples(),
                        existing.degradedMode(),
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);

        Optional<E2eeVaultRecord> saved =
                repository.updateOptimistic(updated, req.expectedVersion());
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "ROTATE_E2EE_VAULT",
                        id,
                        latencyMs,
                        saved.isPresent() ? 200 : 404,
                        now));
        return saved;
    }

    /** Zanzibar-style transitive ReBAC evaluation: OWNER implies EDITOR implies VIEWER. */
    public Optional<RebacDecisionResult> evaluateRebac(
            String vaultId, String tenantId, String principalId, RebacCheckRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null
                || req.subjectId() == null
                || req.subjectId().isBlank()
                || req.requiredPermission() == null
                || req.requiredPermission().isBlank()) {
            throw new IllegalArgumentException("subjectId and requiredPermission are required");
        }
        String required = req.requiredPermission().trim().toUpperCase();
        if (!Set.of("ADMIN", "WRITE", "READ").contains(required)) {
            throw new IllegalArgumentException("requiredPermission must be ADMIN, WRITE, or READ");
        }
        Optional<E2eeVaultRecord> vaultOpt = repository.findByIdAndTenant(vaultId, tenantId);
        if (vaultOpt.isEmpty()) {
            return Optional.empty();
        }
        E2eeVaultRecord vault = vaultOpt.get();
        String subject = req.subjectId().trim();
        String matched = null;
        for (RelationTupleInput tuple : vault.relationTuples()) {
            if (subject.equals(tuple.subjectId()) && satisfies(tuple.relation(), required)) {
                matched = tuple.relation();
                break;
            }
        }
        long evalMicros = Math.max(1L, (System.nanoTime() - startNanos) / 1_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "REBAC_CHECK",
                        vaultId,
                        Math.max(1L, evalMicros / 1_000L),
                        200,
                        clock.instant()));
        return Optional.of(
                new RebacDecisionResult(
                        vaultId, subject, required, matched != null, matched, evalMicros));
    }

    public List<E2eeVaultRecord> listVaults(String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        List<E2eeVaultRecord> items = repository.listByTenant(tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "LIST_E2EE_VAULTS",
                        tenantId,
                        latencyMs,
                        200,
                        clock.instant()));
        return items;
    }

    public Optional<E2eeVaultRecord> getVault(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        Optional<E2eeVaultRecord> found = repository.findByIdAndTenant(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "GET_E2EE_VAULT",
                        id,
                        latencyMs,
                        found.isPresent() ? 200 : 404,
                        clock.instant()));
        return found;
    }

    public boolean deleteVault(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "DELETE_E2EE_VAULT",
                        id,
                        latencyMs,
                        deleted ? 200 : 404,
                        clock.instant()));
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        return repository.listUsageByTenant(tenantId);
    }

    public Map<String, Object> buildCloudEventEnvelope(E2eeVaultRecord record) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("type", EVENT_TYPE);
        envelope.put("id", "evt_" + record.id());
        envelope.put("source", "/rj-stirling-pdf/e2ee-vault/" + record.tenantId());
        envelope.put("subject", record.vaultName());
        envelope.put("time", record.updatedAt().toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("data", record);
        return envelope;
    }

    private static boolean satisfies(String relation, String requiredPermission) {
        return switch (requiredPermission) {
            case "ADMIN" -> "OWNER".equals(relation);
            case "WRITE" -> "OWNER".equals(relation) || "EDITOR".equals(relation);
            case "READ" ->
                    "OWNER".equals(relation)
                            || "EDITOR".equals(relation)
                            || "VIEWER".equals(relation);
            default -> false;
        };
    }

    private static List<RelationTupleInput> normalizeTuples(
            String creatorId, List<RelationTupleInput> requested) {
        Map<String, RelationTupleInput> dedup = new LinkedHashMap<>();
        dedup.put(creatorId + "::OWNER", new RelationTupleInput(creatorId, "OWNER"));
        if (requested != null) {
            for (RelationTupleInput t : requested) {
                if (t == null || t.subjectId() == null || t.subjectId().isBlank()) {
                    throw new IllegalArgumentException("Relation tuple subjectId is required");
                }
                String rel = t.relation() == null ? "" : t.relation().trim().toUpperCase();
                if (!VALID_RELATIONS.contains(rel)) {
                    throw new IllegalArgumentException("Invalid ReBAC relation: " + t.relation());
                }
                dedup.put(
                        t.subjectId().trim() + "::" + rel,
                        new RelationTupleInput(t.subjectId().trim(), rel));
            }
        }
        return List.copyOf(dedup.values());
    }

    private static void validateEnvelope(
            String vaultName, String ciphertextB64, String ivB64, String keyFingerprintSha256) {
        if (vaultName == null || vaultName.isBlank()) {
            throw new IllegalArgumentException("vaultName is required");
        }
        if (ciphertextB64 == null || ciphertextB64.isBlank()) {
            throw new IllegalArgumentException("ciphertextB64 is required");
        }
        if (ivB64 == null || ivB64.isBlank()) {
            throw new IllegalArgumentException("ivB64 is required");
        }
        if (keyFingerprintSha256 == null
                || !keyFingerprintSha256.trim().matches("^[0-9a-fA-F]{64}$")) {
            throw new IllegalArgumentException(
                    "keyFingerprintSha256 must be a 64-hex SHA-256 digest");
        }
        byte[] iv;
        byte[] ct;
        try {
            iv = Base64.getDecoder().decode(ivB64.trim());
            ct = Base64.getDecoder().decode(ciphertextB64.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Invalid Base64 encoding for AES-256-GCM envelope", ex);
        }
        if (iv.length != AES_GCM_IV_BYTES) {
            throw new IllegalArgumentException("AES-256-GCM IV must be exactly 12 bytes");
        }
        if (ct.length <= AES_GCM_MIN_TAG_BYTES) {
            throw new IllegalArgumentException(
                    "AES-256-GCM ciphertext must include 128-bit auth tag");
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
                throw new RateLimitExceededException("Tenant E2EE vault rate limit exceeded");
            }
            bucket.tokens -= 1.0;
        }
    }
}
