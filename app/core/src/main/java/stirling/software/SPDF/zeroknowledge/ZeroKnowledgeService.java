package stirling.software.SPDF.zeroknowledge;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.RamProcessRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.UpdateSessionStateRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeAuditTransition;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeRecord;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeTenantUsage;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class ZeroKnowledgeService {

    public static final String EVENT_TYPE = "com.signet.r43.zero_knowledge_ram_only_processing.v1";
    private static final String GENESIS_HASH = "0".repeat(64);
    private static final String CIPHER_ALG = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final Set<String> ALLOWED_STATES = Set.of("PURGED", "DELIVERED", "ARCHIVED");

    private final ZeroKnowledgeRepository repository;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, AtomicInteger> circuitFailuresByTarget =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UsageCounters> usageByTenant =
            new ConcurrentHashMap<>();

    private static final class UsageCounters {
        final AtomicLong sessions = new AtomicLong();
        final AtomicLong zeroizedBytes = new AtomicLong();
        final AtomicLong webhooksQueued = new AtomicLong();
        final AtomicLong circuitTrips = new AtomicLong();
    }

    @Autowired
    public ZeroKnowledgeService(ZeroKnowledgeRepository repository, ObjectMapper objectMapper) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public boolean isTenantDegraded(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId);
    }

    public void setTenantDegradedMode(String tenantId, boolean enabled) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
    }

    public void resetCircuitBreaker(String tenantId, String webhookTarget) {
        if (webhookTarget != null && !webhookTarget.isBlank()) {
            circuitFailuresByTarget.remove(targetKey(tenantId, webhookTarget.trim()));
        }
    }

    public ZeroKnowledgeRecord processInRam(
            String tenantId, String idempotencyKey, RamProcessRequest request) {
        long startNanos = System.nanoTime();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (request == null
                || request.pdfBase64() == null
                || request.pdfBase64().isBlank()
                || request.webhookTarget() == null
                || request.webhookTarget().isBlank()) {
            throw new IllegalArgumentException("pdfBase64 and webhookTarget are required");
        }
        String target = request.webhookTarget().trim();
        if (!target.startsWith("https://") && !target.startsWith("http://")) {
            throw new IllegalArgumentException("webhookTarget must be an http(s) URL");
        }

        String payloadSha256 = sha256Hex(canonicalPayload(request, target));
        Optional<ZeroKnowledgeRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey.trim());
        if (existing.isPresent()) {
            ZeroKnowledgeRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new ZeroKnowledgeRepository.ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
            return prev;
        }

        byte[] plaintext = null;
        byte[] rawKeyBytes = null;
        byte[] iv = new byte[12];
        byte[] ciphertext = null;
        String plaintextSha256;
        String ciphertextSha256;
        String ivHex;
        long zeroizedBytes = 0L;

        try {
            try {
                plaintext = Base64.getDecoder().decode(request.pdfBase64().trim());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid base64 PDF payload", ex);
            }
            if (plaintext.length < 5
                    || !new String(plaintext, 0, 5, StandardCharsets.US_ASCII)
                            .startsWith("%PDF-")) {
                throw new IllegalArgumentException("Payload is not a valid PDF document");
            }
            plaintextSha256 = sha256Hex(plaintext);

            KeyGenerator kg = KeyGenerator.getInstance("AES");
            kg.init(256, secureRandom);
            SecretKey ephemeralKey = kg.generateKey();
            rawKeyBytes = ephemeralKey.getEncoded();
            secureRandom.nextBytes(iv);
            ivHex = toHex(iv);

            Cipher cipher = Cipher.getInstance(CIPHER_ALG);
            cipher.init(Cipher.ENCRYPT_MODE, ephemeralKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(
                    (tenantId + "|" + idempotencyKey.trim()).getBytes(StandardCharsets.UTF_8));
            ciphertext = cipher.doFinal(plaintext);
            ciphertextSha256 = sha256Hex(ciphertext);
            zeroizedBytes =
                    plaintext.length
                            + (rawKeyBytes == null ? 0 : rawKeyBytes.length)
                            + ciphertext.length;
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("AES-256-GCM RAM-only processing failed", ex);
        } finally {
            if (plaintext != null) {
                Arrays.fill(plaintext, (byte) 0);
            }
            if (rawKeyBytes != null) {
                Arrays.fill(rawKeyBytes, (byte) 0);
            }
            if (ciphertext != null) {
                Arrays.fill(ciphertext, (byte) 0);
            }
        }

        boolean degraded = isTenantDegraded(tenantId);
        String cbKey = targetKey(tenantId, target);
        AtomicInteger failures =
                circuitFailuresByTarget.computeIfAbsent(cbKey, k -> new AtomicInteger(0));
        int attempt = Math.max(0, Math.min(request.attemptNumber(), 10));
        long backoffMs = computeExponentialJitterBackoffMs(attempt);

        String circuitState;
        String webhookStatus;
        boolean tripped = false;
        if (degraded) {
            circuitState = failures.get() >= CIRCUIT_FAILURE_THRESHOLD ? "OPEN" : "DEGRADED_BYPASS";
            webhookStatus = "QUEUED_DEGRADED_LOCAL";
        } else if (failures.get() >= CIRCUIT_FAILURE_THRESHOLD) {
            circuitState = "OPEN";
            webhookStatus = "CIRCUIT_OPEN_DEFERRED";
        } else if (request.simulateWebhookFailure()) {
            int count = failures.incrementAndGet();
            if (count >= CIRCUIT_FAILURE_THRESHOLD) {
                circuitState = "OPEN";
                webhookStatus = "CIRCUIT_TRIPPED_RETRY_SCHEDULED";
                tripped = true;
            } else {
                circuitState = "CLOSED";
                webhookStatus = "RETRY_SCHEDULED";
            }
        } else {
            failures.set(0);
            circuitState = "CLOSED";
            webhookStatus = "CLOUDEVENT_DISPATCHED";
        }

        String recordId = "r43f07_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        String h1 =
                chainChecksum(
                        GENESIS_HASH,
                        recordId,
                        tenantId,
                        1,
                        "ENCRYPTED_AND_ZEROIZED",
                        ciphertextSha256);
        ZeroKnowledgeAuditTransition t1 =
                new ZeroKnowledgeAuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        1,
                        "ENCRYPTED_AND_ZEROIZED",
                        GENESIS_HASH,
                        h1,
                        EVENT_TYPE,
                        now);

        String finalState = degraded ? "ZEROIZED_DEGRADED" : "ZEROIZED";
        String h2 =
                chainChecksum(
                        h1, recordId, tenantId, 2, finalState, webhookStatus + "|" + circuitState);
        ZeroKnowledgeAuditTransition t2 =
                new ZeroKnowledgeAuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        2,
                        finalState,
                        h1,
                        h2,
                        EVENT_TYPE,
                        now);

        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        ZeroKnowledgeRecord candidate =
                new ZeroKnowledgeRecord(
                        recordId,
                        tenantId,
                        idempotencyKey.trim(),
                        payloadSha256,
                        finalState,
                        1L,
                        plaintextSha256,
                        ciphertextSha256,
                        ivHex,
                        CIPHER_ALG,
                        zeroizedBytes,
                        target,
                        webhookStatus,
                        backoffMs,
                        circuitState,
                        h2,
                        degraded,
                        latencyMs,
                        now,
                        now,
                        List.of(t1, t2));

        ZeroKnowledgeRecord saved = repository.insertIdempotent(candidate);
        if (saved.id().equals(recordId)) {
            UsageCounters counters =
                    usageByTenant.computeIfAbsent(tenantId, k -> new UsageCounters());
            counters.sessions.incrementAndGet();
            counters.zeroizedBytes.addAndGet(zeroizedBytes);
            counters.webhooksQueued.incrementAndGet();
            if (tripped) {
                counters.circuitTrips.incrementAndGet();
            }
        }
        return saved;
    }

    public Optional<ZeroKnowledgeRecord> getSession(String tenantId, String id) {
        return repository.findByTenantAndId(tenantId, id);
    }

    public List<ZeroKnowledgeRecord> listSessions(String tenantId) {
        return repository.listByTenant(tenantId);
    }

    public Optional<ZeroKnowledgeRecord> updateState(
            String tenantId, String id, UpdateSessionStateRequest req) {
        if (req == null
                || req.targetState() == null
                || !ALLOWED_STATES.contains(req.targetState())) {
            throw new IllegalArgumentException("targetState must be one of " + ALLOWED_STATES);
        }
        Optional<ZeroKnowledgeRecord> existing = repository.findByTenantAndId(tenantId, id);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        ZeroKnowledgeRecord current = existing.get();
        int nextSeq = current.auditTrail().size() + 1;
        Instant now = Instant.now();
        String nextHash =
                chainChecksum(
                        current.auditChecksum(),
                        id,
                        tenantId,
                        nextSeq,
                        req.targetState(),
                        req.reason() == null ? "" : req.reason());
        ZeroKnowledgeAuditTransition t =
                new ZeroKnowledgeAuditTransition(
                        UUID.randomUUID().toString(),
                        id,
                        tenantId,
                        nextSeq,
                        req.targetState(),
                        current.auditChecksum(),
                        nextHash,
                        EVENT_TYPE,
                        now);
        return repository.updateWithOptimisticLock(
                tenantId, id, req.expectedVersion(), req.targetState(), nextHash, t, now);
    }

    public boolean deleteSession(String tenantId, String id) {
        return repository.deleteCascade(tenantId, id);
    }

    public ZeroKnowledgeTenantUsage getUsage(String tenantId) {
        UsageCounters c = usageByTenant.get(tenantId);
        return new ZeroKnowledgeTenantUsage(
                tenantId,
                c == null ? 0L : c.sessions.get(),
                c == null ? 0L : c.zeroizedBytes.get(),
                c == null ? 0L : c.webhooksQueued.get(),
                c == null ? 0L : c.circuitTrips.get(),
                isTenantDegraded(tenantId));
    }

    long computeExponentialJitterBackoffMs(int attempt) {
        long base = 250L * (1L << Math.min(attempt, 8));
        long jitter = secureRandom.nextInt(125);
        return Math.min(60_000L, base + jitter);
    }

    private String canonicalPayload(RamProcessRequest req, String target) {
        Map<String, Object> m = new TreeMap<>();
        m.put("pdfBase64", req.pdfBase64().trim());
        m.put("webhookTarget", target);
        m.put("simulateWebhookFailure", req.simulateWebhookFailure());
        m.put("attemptNumber", req.attemptNumber());
        try {
            return objectMapper.writeValueAsString(m);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to canonicalize R43-F07 payload", ex);
        }
    }

    private static String targetKey(String tenantId, String target) {
        return tenantId + "::" + target;
    }

    private static String chainChecksum(
            String prev, String recordId, String tenantId, int seq, String state, String detail) {
        return sha256Hex(
                prev + "|" + recordId + "|" + tenantId + "|" + seq + "|" + state + "|" + detail);
    }

    private static String sha256Hex(String input) {
        return sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] input) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(input));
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
}
