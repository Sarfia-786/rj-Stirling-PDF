package stirling.software.SPDF.r62wcagtag;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.CreateWcagTreeRequest;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.CreateWcagTreeResult;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.UpdateWcagTreeRequest;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.ValidateWcagTreeRequest;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTagException;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTreeRecord;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTreeUsageRecord;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTreeValidationResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Business logic for R43-F62 Accessibility Tag Tree Editor (WCAG). */
@Service
public class R62WcagTagService {

    private static final String HMAC_ALG = "HmacSHA256";

    private final R62WcagTagRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] auditKey;

    @Autowired
    public R62WcagTagService(
            R62WcagTagRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r62.wcag.audit-hmac-secret:}") String configuredSecret) {
        this(repository, objectMapper, resolveKey(configuredSecret));
    }

    public R62WcagTagService(
            R62WcagTagRepository repository, ObjectMapper objectMapper, byte[] auditKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (auditKey == null || auditKey.length < 32) {
            throw new IllegalArgumentException("auditKey must be at least 32 bytes");
        }
        this.auditKey = auditKey.clone();
    }

    public CreateWcagTreeResult createTree(
            String tenantId,
            String actorId,
            String idempotencyKeyHeader,
            String correlationId,
            CreateWcagTreeRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(actorId, "actorId");
        if (request == null) {
            throw new WcagTagException(400, "INVALID_REQUEST", "Request body is required", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(idempotencyKeyHeader, request.idempotencyKey());
        String profileName = requireBoundedText(request.profileName(), "profileName", 255);
        String wcagLevel = normalizeWcagLevel(request.wcagLevel());
        String documentLang = normalizeLang(request.documentLang());
        int nodeCount = validateNodeCount(request.nodeCount());
        boolean requireAltText = request.requireAltText() == null || request.requireAltText();

        String payloadSha =
                computePayloadSha256(
                        profileName, wcagLevel, documentLang, nodeCount, requireAltText);

        Optional<WcagTreeRecord> existing =
                repository.findByIdempotencyKey(tenantId, idempotencyKey);
        if (existing.isPresent()) {
            WcagTreeRecord found = existing.get();
            if (!found.payloadSha256().equals(payloadSha)) {
                throw new WcagTagException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a different request payload",
                        false);
            }
            recordUsage(
                    tenantId,
                    found.id(),
                    "CREATE_REPLAY",
                    actorId,
                    idempotencyKey,
                    found.nodeCount(),
                    200,
                    "TREE_REPLAYED",
                    correlationId);
            return new CreateWcagTreeResult(found, true);
        }

        Instant now = Instant.now();
        String id = "wcag_" + UUID.randomUUID().toString().replace("-", "");
        String status = "DRAFT";
        int version = 1;
        String auditHmac = computeAuditHmac(tenantId, id, wcagLevel, status, payloadSha, version);

        WcagTreeRecord record =
                new WcagTreeRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        profileName,
                        wcagLevel,
                        documentLang,
                        nodeCount,
                        requireAltText,
                        auditHmac,
                        status,
                        payloadSha,
                        version,
                        actorId,
                        now,
                        now);
        WcagTreeRecord saved = repository.insert(record);
        recordUsage(
                tenantId,
                saved.id(),
                "CREATE",
                actorId,
                idempotencyKey,
                saved.nodeCount(),
                201,
                "TREE_CREATED",
                correlationId);
        return new CreateWcagTreeResult(saved, false);
    }

    public WcagTreeRecord getTree(String tenantId, String treeId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(treeId, "treeId");
        return repository
                .findById(tenantId, treeId)
                .orElseThrow(
                        () ->
                                new WcagTagException(
                                        404,
                                        "NOT_FOUND",
                                        "WCAG tag tree not found for tenant",
                                        false));
    }

    public List<WcagTreeRecord> listTrees(String tenantId, String statusFilter, int limit) {
        requireNonBlank(tenantId, "tenantId");
        String normalizedStatus = null;
        if (statusFilter != null && !statusFilter.isBlank()) {
            normalizedStatus = normalizeStatus(statusFilter);
        }
        return repository.listByTenant(tenantId, normalizedStatus, limit);
    }

    public WcagTreeRecord updateTree(
            String tenantId,
            String actorId,
            String treeId,
            String correlationId,
            UpdateWcagTreeRequest request) {
        if (request == null) {
            throw new WcagTagException(400, "INVALID_REQUEST", "Request body is required", false);
        }
        WcagTreeRecord current = getTree(tenantId, treeId);
        int expectedVersion =
                request.expectedVersion() == null ? current.version() : request.expectedVersion();
        if (expectedVersion != current.version()) {
            throw new WcagTagException(
                    409,
                    "VERSION_CONFLICT",
                    "Expected version does not match current record version",
                    false);
        }

        String profileName =
                request.profileName() == null || request.profileName().isBlank()
                        ? current.profileName()
                        : requireBoundedText(request.profileName(), "profileName", 255);
        String wcagLevel =
                request.wcagLevel() == null || request.wcagLevel().isBlank()
                        ? current.wcagLevel()
                        : normalizeWcagLevel(request.wcagLevel());
        String documentLang =
                request.documentLang() == null || request.documentLang().isBlank()
                        ? current.documentLang()
                        : normalizeLang(request.documentLang());
        int nodeCount =
                request.nodeCount() == null
                        ? current.nodeCount()
                        : validateNodeCount(request.nodeCount());
        boolean requireAltText =
                request.requireAltText() == null
                        ? current.requireAltText()
                        : request.requireAltText();
        String status =
                request.status() == null || request.status().isBlank()
                        ? current.status()
                        : normalizeStatus(request.status());

        int nextVersion = current.version() + 1;
        String payloadSha =
                computePayloadSha256(
                        profileName, wcagLevel, documentLang, nodeCount, requireAltText);
        String auditHmac =
                computeAuditHmac(
                        tenantId, current.id(), wcagLevel, status, payloadSha, nextVersion);
        Instant now = Instant.now();

        WcagTreeRecord updated =
                new WcagTreeRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        profileName,
                        wcagLevel,
                        documentLang,
                        nodeCount,
                        requireAltText,
                        auditHmac,
                        status,
                        payloadSha,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        if (!repository.updateWithVersion(updated, expectedVersion)) {
            throw new WcagTagException(
                    409,
                    "VERSION_CONFLICT",
                    "Concurrent modification detected while updating WCAG tag tree",
                    true);
        }

        recordUsage(
                tenantId,
                updated.id(),
                "UPDATE",
                actorId,
                current.idempotencyKey(),
                updated.nodeCount(),
                200,
                "TREE_UPDATED",
                correlationId);
        return updated;
    }

    public WcagTreeValidationResponse validateTree(
            String tenantId,
            String actorId,
            String treeId,
            String correlationId,
            ValidateWcagTreeRequest request) {
        WcagTreeRecord current = getTree(tenantId, treeId);
        ValidateWcagTreeRequest effective =
                request == null
                        ? new ValidateWcagTreeRequest(true, true, true, current.documentLang())
                        : request;

        List<String> findings = new ArrayList<>();
        String lang =
                effective.documentLang() == null || effective.documentLang().isBlank()
                        ? current.documentLang()
                        : effective.documentLang().trim();
        if (lang.length() < 2) {
            findings.add("MISSING_DOCUMENT_LANGUAGE");
        }
        if (current.requireAltText() && Boolean.FALSE.equals(effective.altTextPresent())) {
            findings.add("MISSING_ALT_TEXT");
        }
        if (Boolean.FALSE.equals(effective.logicalReadingOrder())) {
            findings.add("INVALID_READING_ORDER");
        }
        if (("PDF_UA_1".equals(current.wcagLevel())
                        || "PDF_UA_2".equals(current.wcagLevel())
                        || "WCAG_21_AAA".equals(current.wcagLevel()))
                && Boolean.FALSE.equals(effective.tableHeadersMarked())) {
            findings.add("MISSING_TABLE_HEADERS");
        }

        boolean compliant = findings.isEmpty();
        String nextStatus = compliant ? "VALIDATED" : "NON_COMPLIANT";
        int nextVersion = current.version() + 1;
        String auditHmac =
                computeAuditHmac(
                        tenantId,
                        current.id(),
                        current.wcagLevel(),
                        nextStatus,
                        current.payloadSha256(),
                        nextVersion);
        Instant now = Instant.now();

        WcagTreeRecord updated =
                new WcagTreeRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.profileName(),
                        current.wcagLevel(),
                        current.documentLang(),
                        current.nodeCount(),
                        current.requireAltText(),
                        auditHmac,
                        nextStatus,
                        current.payloadSha256(),
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        if (!repository.updateWithVersion(updated, current.version())) {
            throw new WcagTagException(
                    409,
                    "VERSION_CONFLICT",
                    "Concurrent modification detected during WCAG validation",
                    true);
        }

        recordUsage(
                tenantId,
                updated.id(),
                "VALIDATE",
                actorId,
                current.idempotencyKey(),
                updated.nodeCount(),
                200,
                compliant ? "VALIDATION_PASSED" : "VALIDATION_FAILED",
                correlationId);

        return new WcagTreeValidationResponse(
                updated.id(),
                updated.tenantId(),
                updated.wcagLevel(),
                updated.status(),
                compliant,
                List.copyOf(findings),
                updated.auditHmac(),
                updated.version(),
                correlationId,
                now);
    }

    public void deleteTree(String tenantId, String actorId, String treeId, String correlationId) {
        WcagTreeRecord current = getTree(tenantId, treeId);
        recordUsage(
                tenantId,
                current.id(),
                "DELETE",
                actorId,
                current.idempotencyKey(),
                current.nodeCount(),
                204,
                "TREE_DELETED",
                correlationId);
        if (!repository.deleteById(tenantId, treeId)) {
            throw new WcagTagException(
                    404, "NOT_FOUND", "WCAG tag tree already deleted or not found", false);
        }
    }

    public List<WcagTreeUsageRecord> listUsage(String tenantId, String treeId, int limit) {
        getTree(tenantId, treeId);
        return repository.listUsageByTree(tenantId, treeId, limit);
    }

    public boolean verifyAuditHmac(WcagTreeRecord record) {
        if (record == null || record.auditHmac() == null) {
            return false;
        }
        String expected =
                computeAuditHmac(
                        record.tenantId(),
                        record.id(),
                        record.wcagLevel(),
                        record.status(),
                        record.payloadSha256(),
                        record.version());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                record.auditHmac().getBytes(StandardCharsets.UTF_8));
    }

    private void recordUsage(
            String tenantId,
            String treeId,
            String operation,
            String actorId,
            String idempotencyKey,
            int nodeCount,
            int httpStatus,
            String eventType,
            String correlationId) {
        WcagTreeUsageRecord usage =
                new WcagTreeUsageRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        treeId,
                        operation,
                        actorId,
                        idempotencyKey,
                        nodeCount,
                        httpStatus,
                        eventType,
                        correlationId == null || correlationId.isBlank()
                                ? UUID.randomUUID().toString()
                                : correlationId,
                        Instant.now());
        repository.insertUsage(usage);
    }

    private String computePayloadSha256(
            String profileName,
            String wcagLevel,
            String documentLang,
            int nodeCount,
            boolean requireAltText) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("profileName", profileName);
        canonical.put("wcagLevel", wcagLevel);
        canonical.put("documentLang", documentLang);
        canonical.put("nodeCount", nodeCount);
        canonical.put("requireAltText", requireAltText);
        try {
            byte[] json = objectMapper.writeValueAsBytes(canonical);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(json));
        } catch (JacksonException | GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute payload SHA-256", ex);
        }
    }

    private String computeAuditHmac(
            String tenantId,
            String treeId,
            String wcagLevel,
            String status,
            String payloadSha256,
            int version) {
        String input =
                tenantId
                        + "|"
                        + treeId
                        + "|"
                        + wcagLevel
                        + "|"
                        + status
                        + "|"
                        + payloadSha256
                        + "|"
                        + version;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(auditKey, HMAC_ALG));
            return toHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute audit HMAC-SHA256", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        if (headerKey != null && !headerKey.isBlank()) {
            return requireBoundedText(headerKey, "Idempotency-Key", 128);
        }
        if (bodyKey != null && !bodyKey.isBlank()) {
            return requireBoundedText(bodyKey, "idempotencyKey", 128);
        }
        throw new WcagTagException(
                400,
                "MISSING_IDEMPOTENCY_KEY",
                "Idempotency-Key header or field is required",
                false);
    }

    private static String normalizeWcagLevel(String level) {
        if (level == null || level.isBlank()) {
            return "WCAG_21_AA";
        }
        String normalized = level.trim().toUpperCase(Locale.ROOT);
        if (!R62WcagTagModels.VALID_WCAG_LEVELS.contains(normalized)) {
            throw new WcagTagException(
                    400, "INVALID_WCAG_LEVEL", "Unsupported wcagLevel: " + level, false);
        }
        return normalized;
    }

    private static String normalizeStatus(String status) {
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!R62WcagTagModels.VALID_STATUSES.contains(normalized)) {
            throw new WcagTagException(
                    400, "INVALID_STATUS", "Unsupported status: " + status, false);
        }
        return normalized;
    }

    private static String normalizeLang(String lang) {
        if (lang == null || lang.isBlank()) {
            return "en";
        }
        String trimmed = lang.trim();
        if (trimmed.length() > 16) {
            throw new WcagTagException(
                    400, "INVALID_LANG", "documentLang must be at most 16 characters", false);
        }
        return trimmed;
    }

    private static int validateNodeCount(Integer nodeCount) {
        if (nodeCount == null) {
            throw new WcagTagException(400, "INVALID_NODE_COUNT", "nodeCount is required", false);
        }
        if (nodeCount < R62WcagTagModels.MIN_NODE_COUNT
                || nodeCount > R62WcagTagModels.MAX_NODE_COUNT) {
            throw new WcagTagException(
                    400,
                    "INVALID_NODE_COUNT",
                    "nodeCount must be between "
                            + R62WcagTagModels.MIN_NODE_COUNT
                            + " and "
                            + R62WcagTagModels.MAX_NODE_COUNT,
                    false);
        }
        return nodeCount;
    }

    private static String requireBoundedText(String value, String fieldName, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new WcagTagException(
                    400, "INVALID_FIELD", fieldName + " must not be blank", false);
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new WcagTagException(
                    400,
                    "INVALID_FIELD",
                    fieldName + " must be at most " + maxLen + " characters",
                    false);
        }
        return trimmed;
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new WcagTagException(
                    400, "INVALID_FIELD", fieldName + " must not be blank", false);
        }
    }

    private static byte[] resolveKey(String configuredSecret) {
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
}
