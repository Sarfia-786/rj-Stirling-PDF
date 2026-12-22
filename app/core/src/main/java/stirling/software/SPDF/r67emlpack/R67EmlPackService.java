package stirling.software.SPDF.r67emlpack;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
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

import stirling.software.SPDF.r67emlpack.R67EmlPackModels.CreateEmlPackRequest;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackException;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackUsageRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.UpdateEmlPackRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F67 Portfolio Attachment & Email EML Packs. Uses SHA-256 payload
 * digests and HMAC-SHA256 pack seals with Jackson 3 canonical serialization.
 */
@Service
public class R67EmlPackService {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final String SHA256_ALG = "SHA-256";

    private final R67EmlPackRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;

    @Autowired
    public R67EmlPackService(
            R67EmlPackRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r67.emlpack.hmac-secret:}") String configuredHmacSecret) {
        this(repository, objectMapper, deriveHmacKey(configuredHmacSecret));
    }

    public R67EmlPackService(
            R67EmlPackRepository repository, ObjectMapper objectMapper, byte[] hmacKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
    }

    public CreateResult createPack(
            String tenantId,
            String actorId,
            String correlationId,
            String headerIdempotencyKey,
            CreateEmlPackRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(actorId, "actorId");
        if (request == null) {
            throw new EmlPackException(400, "INVALID_REQUEST", "Request body must not be null");
        }

        String idempotencyKey = firstNonBlank(request.idempotencyKey(), headerIdempotencyKey);
        if (idempotencyKey == null) {
            throw new EmlPackException(
                    400, "MISSING_IDEMPOTENCY_KEY", "idempotencyKey or X-Idempotency-Key required");
        }
        String packName = requireNonBlank(request.packName(), "packName");
        String sourceFormat = normalizeSourceFormat(request.sourceFormat());
        int attachmentCount = validateAttachmentCount(request.attachmentCount());
        boolean embedPdfa3 =
                request.embedAttachmentsAsPdfa3() == null || request.embedAttachmentsAsPdfa3();
        boolean stripTrackingPixels =
                request.stripTrackingPixels() == null || request.stripTrackingPixels();

        String payloadSha256 =
                computePayloadSha256(
                        packName,
                        sourceFormat,
                        attachmentCount,
                        embedPdfa3,
                        stripTrackingPixels,
                        request.rawPayload());

        Optional<EmlPackRecord> existingOpt =
                repository.findByIdempotencyKey(tenantId, idempotencyKey);
        if (existingOpt.isPresent()) {
            EmlPackRecord existing = existingOpt.get();
            if (!existing.payloadSha256().equals(payloadSha256)) {
                throw new EmlPackException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a different payload digest");
            }
            recordUsage(
                    existing,
                    "CREATE_REPLAY",
                    actorId,
                    idempotencyKey,
                    200,
                    "EML_PACK_REPLAYED",
                    correlationId);
            return new CreateResult(existing, true);
        }

        Instant now = Instant.now();
        String id = "eml_" + UUID.randomUUID().toString().replace("-", "");
        String status = "DRAFT";
        String packHmac =
                computePackHmac(
                        tenantId,
                        id,
                        sourceFormat,
                        attachmentCount,
                        embedPdfa3,
                        stripTrackingPixels,
                        status,
                        payloadSha256);

        EmlPackRecord toInsert =
                new EmlPackRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        packName,
                        sourceFormat,
                        attachmentCount,
                        embedPdfa3,
                        stripTrackingPixels,
                        packHmac,
                        status,
                        payloadSha256,
                        1L,
                        actorId,
                        now,
                        now);

        EmlPackRecord created = repository.insertPack(toInsert);
        recordUsage(
                created, "CREATE", actorId, idempotencyKey, 201, "EML_PACK_CREATED", correlationId);
        return new CreateResult(created, false);
    }

    public EmlPackRecord getPack(
            String tenantId, String packId, String actorId, String correlationId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(packId, "packId");
        EmlPackRecord record =
                repository
                        .findById(tenantId, packId)
                        .orElseThrow(
                                () ->
                                        new EmlPackException(
                                                404,
                                                "PACK_NOT_FOUND",
                                                "EML pack not found: " + packId));
        recordUsage(record, "READ", actorId, null, 200, "EML_PACK_READ", correlationId);
        return record;
    }

    public List<EmlPackRecord> listPacks(String tenantId, String statusFilter, int limit) {
        requireNonBlank(tenantId, "tenantId");
        String normalizedStatus = null;
        if (statusFilter != null && !statusFilter.isBlank()) {
            normalizedStatus = normalizeStatus(statusFilter);
        }
        return repository.listByTenant(tenantId, normalizedStatus, limit);
    }

    public EmlPackRecord updatePack(
            String tenantId,
            String packId,
            String actorId,
            String correlationId,
            UpdateEmlPackRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(packId, "packId");
        if (request == null
                || request.expectedVersion() == null
                || request.expectedVersion() < 1L) {
            throw new EmlPackException(
                    400, "INVALID_VERSION", "expectedVersion (>= 1) is required for updates");
        }

        EmlPackRecord existing =
                repository
                        .findById(tenantId, packId)
                        .orElseThrow(
                                () ->
                                        new EmlPackException(
                                                404,
                                                "PACK_NOT_FOUND",
                                                "EML pack not found: " + packId));

        if (existing.version() != request.expectedVersion()) {
            throw new EmlPackException(
                    409,
                    "VERSION_CONFLICT",
                    "Expected version "
                            + request.expectedVersion()
                            + " does not match current version "
                            + existing.version());
        }

        String packName =
                request.packName() == null || request.packName().isBlank()
                        ? existing.packName()
                        : request.packName().trim();
        String sourceFormat =
                request.sourceFormat() == null || request.sourceFormat().isBlank()
                        ? existing.sourceFormat()
                        : normalizeSourceFormat(request.sourceFormat());
        int attachmentCount =
                request.attachmentCount() == null
                        ? existing.attachmentCount()
                        : validateAttachmentCount(request.attachmentCount());
        boolean embedPdfa3 =
                request.embedAttachmentsAsPdfa3() == null
                        ? existing.embedAttachmentsAsPdfa3()
                        : request.embedAttachmentsAsPdfa3();
        boolean stripTrackingPixels =
                request.stripTrackingPixels() == null
                        ? existing.stripTrackingPixels()
                        : request.stripTrackingPixels();
        String status =
                request.status() == null || request.status().isBlank()
                        ? existing.status()
                        : normalizeStatus(request.status());

        validateStatusTransition(existing.status(), status);

        String payloadSha256 =
                computePayloadSha256(
                        packName,
                        sourceFormat,
                        attachmentCount,
                        embedPdfa3,
                        stripTrackingPixels,
                        null);
        String packHmac =
                computePackHmac(
                        tenantId,
                        packId,
                        sourceFormat,
                        attachmentCount,
                        embedPdfa3,
                        stripTrackingPixels,
                        status,
                        payloadSha256);

        EmlPackRecord updated =
                new EmlPackRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        packName,
                        sourceFormat,
                        attachmentCount,
                        embedPdfa3,
                        stripTrackingPixels,
                        packHmac,
                        status,
                        payloadSha256,
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        Instant.now());

        boolean applied = repository.updatePackOptimistic(updated, request.expectedVersion());
        if (!applied) {
            throw new EmlPackException(
                    409,
                    "VERSION_CONFLICT",
                    "Concurrent modification detected for EML pack: " + packId);
        }

        recordUsage(updated, "UPDATE", actorId, null, 200, "EML_PACK_UPDATED", correlationId);
        return updated;
    }

    public void deletePack(String tenantId, String packId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(packId, "packId");
        boolean deleted = repository.deletePack(tenantId, packId);
        if (!deleted) {
            throw new EmlPackException(404, "PACK_NOT_FOUND", "EML pack not found: " + packId);
        }
    }

    public List<EmlPackUsageRecord> listUsage(String tenantId, String packId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(packId, "packId");
        repository
                .findById(tenantId, packId)
                .orElseThrow(
                        () ->
                                new EmlPackException(
                                        404, "PACK_NOT_FOUND", "EML pack not found: " + packId));
        return repository.listUsageByPack(tenantId, packId);
    }

    public boolean verifyPackSeal(EmlPackRecord record) {
        String expected =
                computePackHmac(
                        record.tenantId(),
                        record.id(),
                        record.sourceFormat(),
                        record.attachmentCount(),
                        record.embedAttachmentsAsPdfa3(),
                        record.stripTrackingPixels(),
                        record.status(),
                        record.payloadSha256());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                record.packHmac().getBytes(StandardCharsets.UTF_8));
    }

    private void recordUsage(
            EmlPackRecord pack,
            String operation,
            String actorId,
            String idempotencyKey,
            int httpStatus,
            String eventType,
            String correlationId) {
        String corr =
                (correlationId == null || correlationId.isBlank())
                        ? UUID.randomUUID().toString()
                        : correlationId.trim();
        EmlPackUsageRecord usage =
                new EmlPackUsageRecord(
                        "emlu_" + UUID.randomUUID().toString().replace("-", ""),
                        pack.tenantId(),
                        pack.id(),
                        operation,
                        actorId == null || actorId.isBlank() ? "unknown" : actorId,
                        idempotencyKey,
                        pack.attachmentCount(),
                        httpStatus,
                        eventType,
                        corr,
                        Instant.now());
        repository.insertUsage(usage);
    }

    private String computePayloadSha256(
            String packName,
            String sourceFormat,
            int attachmentCount,
            boolean embedPdfa3,
            boolean stripTrackingPixels,
            String rawPayload) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("attachmentCount", attachmentCount);
        canonical.put("embedAttachmentsAsPdfa3", embedPdfa3);
        canonical.put("packName", packName);
        canonical.put("rawPayload", rawPayload == null ? "" : rawPayload);
        canonical.put("sourceFormat", sourceFormat);
        canonical.put("stripTrackingPixels", stripTrackingPixels);
        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(canonical);
            return sha256Hex(jsonBytes);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize EML pack payload", ex);
        }
    }

    private String computePackHmac(
            String tenantId,
            String packId,
            String sourceFormat,
            int attachmentCount,
            boolean embedPdfa3,
            boolean stripTrackingPixels,
            String status,
            String payloadSha256) {
        String signingInput =
                String.join(
                        "|",
                        tenantId,
                        packId,
                        sourceFormat,
                        Integer.toString(attachmentCount),
                        Boolean.toString(embedPdfa3),
                        Boolean.toString(stripTrackingPixels),
                        status,
                        payloadSha256);
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            byte[] digest = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String sha256Hex(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance(SHA256_ALG);
            return toHex(md.digest(input));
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

    private static byte[] deriveHmacKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance(SHA256_ALG)
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }

    private static String normalizeSourceFormat(String value) {
        String normalized = requireNonBlank(value, "sourceFormat").toUpperCase(Locale.ROOT);
        if (!R67EmlPackModels.VALID_SOURCE_FORMATS.contains(normalized)) {
            throw new EmlPackException(
                    400, "INVALID_SOURCE_FORMAT", "Unsupported sourceFormat: " + value);
        }
        return normalized;
    }

    private static String normalizeStatus(String value) {
        String normalized = requireNonBlank(value, "status").toUpperCase(Locale.ROOT);
        if (!R67EmlPackModels.VALID_STATUSES.contains(normalized)) {
            throw new EmlPackException(400, "INVALID_STATUS", "Unsupported status: " + value);
        }
        return normalized;
    }

    private static int validateAttachmentCount(Integer count) {
        if (count == null) {
            return 0;
        }
        if (count < R67EmlPackModels.MIN_ATTACHMENT_COUNT
                || count > R67EmlPackModels.MAX_ATTACHMENT_COUNT) {
            throw new EmlPackException(
                    400, "INVALID_ATTACHMENT_COUNT", "attachmentCount must be between 0 and 500");
        }
        return count;
    }

    private static void validateStatusTransition(String currentStatus, String nextStatus) {
        if (currentStatus.equals(nextStatus)) {
            return;
        }
        boolean allowed =
                switch (currentStatus) {
                    case "DRAFT" -> "PACKAGED".equals(nextStatus) || "ARCHIVED".equals(nextStatus);
                    case "PACKAGED" -> "SEALED".equals(nextStatus) || "ARCHIVED".equals(nextStatus);
                    case "SEALED" -> "ARCHIVED".equals(nextStatus);
                    case "ARCHIVED" -> false;
                    default -> false;
                };
        if (!allowed) {
            throw new EmlPackException(
                    409,
                    "INVALID_STATUS_TRANSITION",
                    "Cannot transition EML pack from " + currentStatus + " to " + nextStatus);
        }
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new EmlPackException(400, "VALIDATION_ERROR", fieldName + " must not be blank");
        }
        return value.trim();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }

    public record CreateResult(EmlPackRecord record, boolean idempotentReplay) {}
}
