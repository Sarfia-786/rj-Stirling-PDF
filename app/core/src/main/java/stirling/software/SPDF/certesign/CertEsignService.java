package stirling.software.SPDF.certesign;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.certesign.CertEsignModels.CertEsignAuditTransition;
import stirling.software.SPDF.certesign.CertEsignModels.CertEsignRecord;
import stirling.software.SPDF.certesign.CertEsignModels.CertEsignTenantUsage;
import stirling.software.SPDF.certesign.CertEsignModels.FederatedQueryRequest;
import stirling.software.SPDF.certesign.CertEsignModels.RankedEnvelopeHit;
import stirling.software.SPDF.certesign.CertEsignModels.SignEnvelopeRequest;
import stirling.software.SPDF.certesign.CertEsignModels.UpdateEnvelopeStateRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class CertEsignService {

    public static final String EVENT_TYPE =
            "com.signet.r43.cryptographic_cert_r33_e_sign_bridge.v1";
    private static final String GENESIS_HASH = "0".repeat(64);
    private static final String SIG_ALG = "SHA256withECDSA";
    private static final Set<String> ALLOWED_STATES =
            Set.of("COUNTERSIGNED", "REVOKED", "ARCHIVED");
    private static final double RRF_K = 60.0;

    private final CertEsignRepository repository;
    private final ObjectMapper objectMapper;
    private final KeyPair detachedReceiptTestKey;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, UsageCounters> usageByTenant =
            new ConcurrentHashMap<>();

    private static final class UsageCounters {
        final AtomicLong signed = new AtomicLong();
        final AtomicLong verifications = new AtomicLong();
        final AtomicLong queries = new AtomicLong();
    }

    @Autowired
    public CertEsignService(CertEsignRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, null);
    }

    // Explicit local test seam only. Spring never creates or injects a signing key here.
    CertEsignService(
            CertEsignRepository repository,
            ObjectMapper objectMapper,
            KeyPair detachedReceiptTestKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.detachedReceiptTestKey = detachedReceiptTestKey;
    }

    static final class SigningUnavailableException extends RuntimeException {
        SigningUnavailableException(String message) {
            super(message);
        }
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

    public CertEsignRecord signEnvelope(
            String tenantId, String idempotencyKey, SignEnvelopeRequest request) {
        long startNanos = System.nanoTime();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (request == null
                || request.pdfBase64() == null
                || request.pdfBase64().isBlank()
                || request.signerCn() == null
                || request.signerCn().isBlank()) {
            throw new IllegalArgumentException("pdfBase64 and signerCn are required");
        }

        if (detachedReceiptTestKey == null || isTenantDegraded(tenantId)) {
            throw new SigningUnavailableException(
                    "Certificate-backed signing requires an approved provider and is unavailable");
        }
        byte[] docBytes;
        try {
            docBytes = Base64.getDecoder().decode(request.pdfBase64().trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid base64 document payload", ex);
        }
        if (docBytes.length < 5
                || !new String(docBytes, 0, 5, StandardCharsets.US_ASCII).startsWith("%PDF-")) {
            throw new IllegalArgumentException("Payload is not a valid PDF document");
        }

        Set<String> normalizedTags =
                request.tags() == null ? Set.of() : Set.copyOf(new TreeSet<>(request.tags()));
        String payloadSha256 = sha256Hex(canonicalPayload(request, normalizedTags));

        Optional<CertEsignRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey);
        if (existing.isPresent()) {
            CertEsignRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new CertEsignRepository.ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
            return prev;
        }

        String documentSha256 = sha256Hex(docBytes);
        String certFingerprint =
                sha256Hex(
                        request.certPemOrFingerprint() == null
                                        || request.certPemOrFingerprint().isBlank()
                                ? "CN=" + request.signerCn().trim()
                                : request.certPemOrFingerprint().trim());

        String signingMaterial =
                tenantId
                        + "|"
                        + documentSha256
                        + "|"
                        + request.signerCn().trim()
                        + "|"
                        + certFingerprint;
        String signatureHex = signEcdsaHex(signingMaterial);
        String recordId = "r43f06_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();

        String h1 =
                chainChecksum(
                        GENESIS_HASH, recordId, tenantId, 1, "RECEIPT_PREPARED", certFingerprint);
        CertEsignAuditTransition t1 =
                new CertEsignAuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        1,
                        "RECEIPT_PREPARED",
                        GENESIS_HASH,
                        h1,
                        EVENT_TYPE,
                        now);

        String finalState = "DETACHED_RECEIPT";
        String h2 = chainChecksum(h1, recordId, tenantId, 2, finalState, signatureHex);
        CertEsignAuditTransition t2 =
                new CertEsignAuditTransition(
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
        CertEsignRecord candidate =
                new CertEsignRecord(
                        recordId,
                        tenantId,
                        idempotencyKey.trim(),
                        payloadSha256,
                        finalState,
                        1L,
                        documentSha256,
                        request.signerCn().trim(),
                        certFingerprint,
                        signatureHex,
                        SIG_ALG,
                        normalizedTags,
                        h2,
                        false,
                        latencyMs,
                        now,
                        now,
                        List.of(t1, t2));

        CertEsignRecord saved = repository.insertIdempotent(candidate);
        if (saved.id().equals(recordId)) {
            usageByTenant
                    .computeIfAbsent(tenantId, k -> new UsageCounters())
                    .signed
                    .incrementAndGet();
        }
        return saved;
    }

    public boolean verifyEnvelopeSignature(String tenantId, String id) {
        if (detachedReceiptTestKey == null) {
            throw new SigningUnavailableException(
                    "Certificate-backed verification requires an approved provider and is unavailable");
        }
        Optional<CertEsignRecord> opt = repository.findByTenantAndId(tenantId, id);
        if (opt.isEmpty()) {
            return false;
        }
        usageByTenant
                .computeIfAbsent(tenantId, k -> new UsageCounters())
                .verifications
                .incrementAndGet();
        CertEsignRecord rec = opt.get();
        String signingMaterial =
                rec.tenantId()
                        + "|"
                        + rec.documentSha256()
                        + "|"
                        + rec.signerCn()
                        + "|"
                        + rec.certFingerprintSha256();
        return verifyEcdsaHex(signingMaterial, rec.signatureHex());
    }

    public List<RankedEnvelopeHit> federatedQuery(String tenantId, FederatedQueryRequest query) {
        if (query == null) {
            throw new IllegalArgumentException("Federated query payload is required");
        }
        usageByTenant.computeIfAbsent(tenantId, k -> new UsageCounters()).queries.incrementAndGet();
        int limit = query.limit() <= 0 ? 20 : Math.min(query.limit(), 100);
        String needle =
                query.queryText() == null ? "" : query.queryText().trim().toLowerCase(Locale.ROOT);

        List<CertEsignRecord> filtered = new ArrayList<>();
        for (CertEsignRecord rec : repository.listByTenant(tenantId)) {
            if (query.requiredStates() != null
                    && !query.requiredStates().isEmpty()
                    && !query.requiredStates().contains(rec.state())) {
                continue;
            }
            if (query.allowedTags() != null && !query.allowedTags().isEmpty()) {
                boolean intersects = false;
                for (String tag : rec.tags()) {
                    if (query.allowedTags().contains(tag)) {
                        intersects = true;
                        break;
                    }
                }
                if (!intersects) {
                    continue;
                }
            }
            filtered.add(rec);
        }

        List<CertEsignRecord> byLexical = new ArrayList<>(filtered);
        byLexical.sort(
                Comparator.comparingInt((CertEsignRecord r) -> lexicalScore(r, needle))
                        .reversed()
                        .thenComparing(CertEsignRecord::id));

        List<CertEsignRecord> byRecency = new ArrayList<>(filtered);
        byRecency.sort(
                Comparator.comparing(CertEsignRecord::createdAt)
                        .reversed()
                        .thenComparing(CertEsignRecord::id));

        Map<String, Double> rrf = new LinkedHashMap<>();
        for (int i = 0; i < byLexical.size(); i++) {
            rrf.merge(byLexical.get(i).id(), 1.0 / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < byRecency.size(); i++) {
            rrf.merge(byRecency.get(i).id(), 1.0 / (RRF_K + i + 1), Double::sum);
        }

        Map<String, CertEsignRecord> byId = new LinkedHashMap<>();
        for (CertEsignRecord r : filtered) {
            byId.put(r.id(), r);
        }

        return rrf.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(limit)
                .map(e -> new RankedEnvelopeHit(byId.get(e.getKey()), e.getValue()))
                .toList();
    }

    public Optional<CertEsignRecord> getEnvelope(String tenantId, String id) {
        return repository.findByTenantAndId(tenantId, id);
    }

    public Optional<CertEsignRecord> updateState(
            String tenantId, String id, UpdateEnvelopeStateRequest req) {
        if (req == null
                || req.targetState() == null
                || !ALLOWED_STATES.contains(req.targetState())) {
            throw new IllegalArgumentException("targetState must be one of " + ALLOWED_STATES);
        }
        if ("COUNTERSIGNED".equals(req.targetState())) {
            throw new SigningUnavailableException(
                    "A metadata update cannot create a countersignature");
        }
        Optional<CertEsignRecord> existing = repository.findByTenantAndId(tenantId, id);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        CertEsignRecord current = existing.get();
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
        CertEsignAuditTransition t =
                new CertEsignAuditTransition(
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

    public boolean deleteEnvelope(String tenantId, String id) {
        return repository.deleteCascade(tenantId, id);
    }

    public CertEsignTenantUsage getUsage(String tenantId) {
        UsageCounters c = usageByTenant.get(tenantId);
        return new CertEsignTenantUsage(
                tenantId,
                c == null ? 0L : c.signed.get(),
                c == null ? 0L : c.verifications.get(),
                c == null ? 0L : c.queries.get(),
                isTenantDegraded(tenantId));
    }

    private static int lexicalScore(CertEsignRecord rec, String needle) {
        if (needle.isEmpty()) {
            return 1;
        }
        int score = 0;
        if (rec.signerCn().toLowerCase(Locale.ROOT).contains(needle)) {
            score += 3;
        }
        for (String tag : rec.tags()) {
            if (tag.toLowerCase(Locale.ROOT).contains(needle)) {
                score += 2;
            }
        }
        return score;
    }

    private String canonicalPayload(SignEnvelopeRequest req, Set<String> tags) {
        Map<String, Object> m = new TreeMap<>();
        m.put("pdfBase64", req.pdfBase64());
        m.put("signerCn", req.signerCn().trim());
        m.put(
                "certPemOrFingerprint",
                req.certPemOrFingerprint() == null ? "" : req.certPemOrFingerprint().trim());
        m.put("tags", List.copyOf(tags));
        m.put("reason", req.reason() == null ? "" : req.reason().trim());
        try {
            return objectMapper.writeValueAsString(m);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to canonicalize R43-F06 payload", ex);
        }
    }

    private String signEcdsaHex(String material) {
        try {
            Signature sig = Signature.getInstance(SIG_ALG);
            sig.initSign(detachedReceiptTestKey.getPrivate());
            sig.update(material.getBytes(StandardCharsets.UTF_8));
            return toHex(sig.sign());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("ECDSA signing failed", ex);
        }
    }

    private boolean verifyEcdsaHex(String material, String signatureHex) {
        try {
            Signature sig = Signature.getInstance(SIG_ALG);
            sig.initVerify(detachedReceiptTestKey.getPublic());
            sig.update(material.getBytes(StandardCharsets.UTF_8));
            return sig.verify(fromHex(signatureHex));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return false;
        }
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

    private static byte[] fromHex(String hex) {
        int len = hex.length();
        if (len % 2 != 0) {
            throw new IllegalArgumentException("Invalid hex length");
        }
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] =
                    (byte)
                            ((Character.digit(hex.charAt(i), 16) << 4)
                                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return data;
    }
}
