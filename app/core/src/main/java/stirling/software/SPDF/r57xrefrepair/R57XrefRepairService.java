package stirling.software.SPDF.r57xrefrepair;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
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

import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.CloudEventEnvelope;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.CreateXrefRepairRequest;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.R57XrefRepairException;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.RepairMode;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.RepairStatus;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.ServiceResult;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UpdateXrefRepairRequest;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UsageLedgerRecord;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.XrefRepairRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F57 (Corrupt & Truncated PDF XRef Repair, Part of #6).
 *
 * <p>Uses SHA-256 payload fingerprinting for idempotency conflict detection, HMAC-SHA256 integrity
 * tags, optimistic locking, strict tenant scoping, and append-only usage ledger events.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R57XrefRepairService {

    public static final int MAX_RECOVERED_OBJECTS = 1_000_000;
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String EVENT_SOURCE = "urn:stirling-pdf:rj_stirling_pdf:r57-xref-repair";
    private static final HexFormat HEX = HexFormat.of();

    private final R57XrefRepairRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final Clock clock;

    @Autowired
    public R57XrefRepairService(
            R57XrefRepairRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r57.xref-repair.hmac-secret:${stirling.documents.hmac-secret}}")
                    String configuredSecret) {
        this(repository, objectMapper, resolveHmacKey(configuredSecret), Clock.systemUTC());
    }

    public R57XrefRepairService(
            R57XrefRepairRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC-SHA256 key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ServiceResult<XrefRepairRecord> createRepair(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateXrefRepairRequest request,
            String correlationId) {
        String validTenant = requireNonBlank(tenantId, "tenantId", "INVALID_TENANT");
        String validActor = requireNonBlank(actorId, "actorId", "INVALID_ACTOR");
        if (request == null) {
            throw new R57XrefRepairException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String sourceDocSha256 = validateSha256(request.sourceDocSha256(), "sourceDocSha256");
        RepairMode repairMode = parseRepairMode(request.repairMode());
        int recoveredCount = validateRecoveredCount(request.recoveredObjectsCount());
        boolean linearizeOutput = Boolean.TRUE.equals(request.linearizeOutput());
        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String corrId = resolveCorrelationId(correlationId);

        String payloadSha256 =
                computePayloadSha256(
                        validTenant, sourceDocSha256, repairMode, recoveredCount, linearizeOutput);

        Optional<XrefRepairRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(validTenant, idempotencyKey);
        if (existingOpt.isPresent()) {
            XrefRepairRecord existing = existingOpt.get();
            if (MessageDigest.isEqual(
                    existing.payloadSha256().getBytes(StandardCharsets.UTF_8),
                    payloadSha256.getBytes(StandardCharsets.UTF_8))) {
                return new ServiceResult<>(200, existing, true);
            }
            throw new R57XrefRepairException(
                    409,
                    "IDEMPOTENCY_PAYLOAD_MISMATCH",
                    "Idempotency key was already used with a different request payload",
                    false);
        }

        Instant now = clock.instant();
        String id = "xref_" + UUID.randomUUID().toString().replace("-", "");
        RepairStatus initialStatus = RepairStatus.QUEUED;
        String repairHmac =
                computeRepairHmac(
                        id,
                        validTenant,
                        sourceDocSha256,
                        repairMode,
                        recoveredCount,
                        linearizeOutput,
                        initialStatus,
                        1);

        XrefRepairRecord created =
                new XrefRepairRecord(
                        id,
                        validTenant,
                        idempotencyKey,
                        sourceDocSha256,
                        repairMode,
                        recoveredCount,
                        linearizeOutput,
                        repairHmac,
                        initialStatus,
                        payloadSha256,
                        1,
                        validActor,
                        now,
                        now);

        repository.insertRepair(created);
        repository.insertUsageLedger(
                new UsageLedgerRecord(
                        "usage_" + UUID.randomUUID().toString().replace("-", ""),
                        validTenant,
                        created.id(),
                        "CREATE_REPAIR",
                        validActor,
                        idempotencyKey,
                        created.recoveredObjectsCount(),
                        201,
                        "stirling.pdf.xref_repair.created.v1",
                        corrId,
                        now));
        return new ServiceResult<>(201, created, false);
    }

    public List<XrefRepairRecord> listRepairs(String tenantId, int limit, int offset) {
        String validTenant = requireNonBlank(tenantId, "tenantId", "INVALID_TENANT");
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        int boundedOffset = Math.max(0, offset);
        return repository.listByTenant(validTenant, boundedLimit, boundedOffset);
    }

    public XrefRepairRecord getRepair(String tenantId, String id) {
        String validTenant = requireNonBlank(tenantId, "tenantId", "INVALID_TENANT");
        String validId = requireNonBlank(id, "id", "INVALID_REPAIR_ID");
        return repository
                .findById(validTenant, validId)
                .orElseThrow(
                        () ->
                                new R57XrefRepairException(
                                        404,
                                        "REPAIR_NOT_FOUND",
                                        "XRef repair record not found for tenant",
                                        false));
    }

    public XrefRepairRecord updateRepair(
            String tenantId,
            String actorId,
            String id,
            UpdateXrefRepairRequest request,
            Integer ifMatchVersion,
            String correlationId) {
        String validTenant = requireNonBlank(tenantId, "tenantId", "INVALID_TENANT");
        String validActor = requireNonBlank(actorId, "actorId", "INVALID_ACTOR");
        String validId = requireNonBlank(id, "id", "INVALID_REPAIR_ID");
        if (request == null) {
            throw new R57XrefRepairException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        XrefRepairRecord current = getRepair(validTenant, validId);
        int expectedVersion =
                ifMatchVersion != null
                        ? ifMatchVersion
                        : (request.version() != null ? request.version() : current.version());
        if (expectedVersion != current.version()) {
            throw new R57XrefRepairException(
                    412,
                    "VERSION_CONFLICT",
                    "Optimistic lock version mismatch; expected "
                            + current.version()
                            + " but got "
                            + expectedVersion,
                    true);
        }

        RepairMode nextMode =
                request.repairMode() == null || request.repairMode().isBlank()
                        ? current.repairMode()
                        : parseRepairMode(request.repairMode());
        int nextRecoveredCount =
                request.recoveredObjectsCount() == null
                        ? current.recoveredObjectsCount()
                        : validateRecoveredCount(request.recoveredObjectsCount());
        boolean nextLinearize =
                request.linearizeOutput() == null
                        ? current.linearizeOutput()
                        : request.linearizeOutput();
        RepairStatus nextStatus =
                request.status() == null || request.status().isBlank()
                        ? current.status()
                        : parseRepairStatus(request.status());
        int nextVersion = current.version() + 1;
        Instant now = clock.instant();

        String nextPayloadSha256 =
                computePayloadSha256(
                        validTenant,
                        current.sourceDocSha256(),
                        nextMode,
                        nextRecoveredCount,
                        nextLinearize);
        String nextHmac =
                computeRepairHmac(
                        current.id(),
                        validTenant,
                        current.sourceDocSha256(),
                        nextMode,
                        nextRecoveredCount,
                        nextLinearize,
                        nextStatus,
                        nextVersion);

        XrefRepairRecord updated =
                new XrefRepairRecord(
                        current.id(),
                        validTenant,
                        current.idempotencyKey(),
                        current.sourceDocSha256(),
                        nextMode,
                        nextRecoveredCount,
                        nextLinearize,
                        nextHmac,
                        nextStatus,
                        nextPayloadSha256,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        boolean updatedRow = repository.updateRepairWithOptimisticLock(updated, expectedVersion);
        if (!updatedRow) {
            throw new R57XrefRepairException(
                    412,
                    "VERSION_CONFLICT",
                    "Concurrent modification detected while updating xref repair record",
                    true);
        }

        repository.insertUsageLedger(
                new UsageLedgerRecord(
                        "usage_" + UUID.randomUUID().toString().replace("-", ""),
                        validTenant,
                        updated.id(),
                        "UPDATE_REPAIR",
                        validActor,
                        current.idempotencyKey(),
                        updated.recoveredObjectsCount(),
                        200,
                        "stirling.pdf.xref_repair.updated.v1",
                        resolveCorrelationId(correlationId),
                        now));
        return updated;
    }

    public void deleteRepair(String tenantId, String id) {
        String validTenant = requireNonBlank(tenantId, "tenantId", "INVALID_TENANT");
        String validId = requireNonBlank(id, "id", "INVALID_REPAIR_ID");
        boolean deleted = repository.deleteById(validTenant, validId);
        if (!deleted) {
            throw new R57XrefRepairException(
                    404, "REPAIR_NOT_FOUND", "XRef repair record not found for tenant", false);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String repairId, int limit) {
        String validTenant = requireNonBlank(tenantId, "tenantId", "INVALID_TENANT");
        String validRepairId = requireNonBlank(repairId, "repairId", "INVALID_REPAIR_ID");
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return repository.listUsageByRepair(validTenant, validRepairId, boundedLimit);
    }

    public boolean verifyRepairHmac(XrefRepairRecord record) {
        if (record == null || record.repairHmac() == null) {
            return false;
        }
        String expected =
                computeRepairHmac(
                        record.id(),
                        record.tenantId(),
                        record.sourceDocSha256(),
                        record.repairMode(),
                        record.recoveredObjectsCount(),
                        record.linearizeOutput(),
                        record.status(),
                        record.version());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                record.repairHmac().getBytes(StandardCharsets.UTF_8));
    }

    public CloudEventEnvelope buildCloudEvent(
            XrefRepairRecord record, String eventType, String correlationId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("repairId", record.id());
        data.put("sourceDocSha256", record.sourceDocSha256());
        data.put("repairMode", record.repairMode().name());
        data.put("recoveredObjectsCount", record.recoveredObjectsCount());
        data.put("linearizeOutput", record.linearizeOutput());
        data.put("status", record.status().name());
        data.put("version", record.version());
        return new CloudEventEnvelope(
                "1.0",
                UUID.randomUUID().toString(),
                EVENT_SOURCE,
                eventType,
                clock.instant().toString(),
                "application/json",
                record.tenantId(),
                resolveCorrelationId(correlationId),
                data);
    }

    private String computePayloadSha256(
            String tenantId,
            String sourceDocSha256,
            RepairMode repairMode,
            int recoveredObjectsCount,
            boolean linearizeOutput) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("tenantId", tenantId);
        canonical.put("sourceDocSha256", sourceDocSha256);
        canonical.put("repairMode", repairMode.name());
        canonical.put("recoveredObjectsCount", recoveredObjectsCount);
        canonical.put("linearizeOutput", linearizeOutput);
        try {
            byte[] json = objectMapper.writeValueAsBytes(canonical);
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(sha256.digest(json));
        } catch (JacksonException | GeneralSecurityException ex) {
            throw new R57XrefRepairException(
                    500,
                    "HASH_COMPUTATION_FAILED",
                    "Failed to compute SHA-256 payload digest",
                    false);
        }
    }

    private String computeRepairHmac(
            String id,
            String tenantId,
            String sourceDocSha256,
            RepairMode repairMode,
            int recoveredObjectsCount,
            boolean linearizeOutput,
            RepairStatus status,
            int version) {
        String payload =
                String.join(
                        "|",
                        id,
                        tenantId,
                        sourceDocSha256,
                        repairMode.name(),
                        Integer.toString(recoveredObjectsCount),
                        Boolean.toString(linearizeOutput),
                        status.name(),
                        Integer.toString(version));
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALGORITHM));
            return HEX.formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new R57XrefRepairException(
                    500,
                    "HMAC_COMPUTATION_FAILED",
                    "Failed to compute HMAC-SHA256 integrity tag",
                    false);
        }
    }

    private static RepairMode parseRepairMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return RepairMode.XREF_REBUILD;
        }
        try {
            return RepairMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R57XrefRepairException(
                    400, "INVALID_REPAIR_MODE", "Unsupported repairMode: " + raw, false);
        }
    }

    private static RepairStatus parseRepairStatus(String raw) {
        try {
            return RepairStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R57XrefRepairException(
                    400, "INVALID_REPAIR_STATUS", "Unsupported status: " + raw, false);
        }
    }

    private static int validateRecoveredCount(Integer raw) {
        int value = raw == null ? 0 : raw;
        if (value < 0 || value > MAX_RECOVERED_OBJECTS) {
            throw new R57XrefRepairException(
                    400,
                    "INVALID_RECOVERED_COUNT",
                    "recoveredObjectsCount must be between 0 and " + MAX_RECOVERED_OBJECTS,
                    false);
        }
        return value;
    }

    private static String validateSha256(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new R57XrefRepairException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(Locale.ROOT),
                    fieldName + " is required",
                    false);
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() != 64 || !normalized.matches("[0-9a-f]{64}")) {
            throw new R57XrefRepairException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(Locale.ROOT),
                    fieldName + " must be a 64-character lowercase hexadecimal SHA-256 digest",
                    false);
        }
        return normalized;
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate =
                (headerKey != null && !headerKey.isBlank())
                        ? headerKey.trim()
                        : (bodyKey != null && !bodyKey.isBlank() ? bodyKey.trim() : null);
        if (candidate == null) {
            throw new R57XrefRepairException(
                    400,
                    "MISSING_IDEMPOTENCY_KEY",
                    "Idempotency-Key header or body field is required",
                    false);
        }
        if (candidate.length() > 255) {
            throw new R57XrefRepairException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency key must not exceed 255 characters",
                    false);
        }
        return candidate;
    }

    private static String requireNonBlank(String value, String fieldName, String errorCode) {
        if (value == null || value.isBlank()) {
            throw new R57XrefRepairException(
                    400, errorCode, fieldName + " must not be blank", false);
        }
        return value.trim();
    }

    private static String resolveCorrelationId(String correlationId) {
        return (correlationId == null || correlationId.isBlank())
                ? UUID.randomUUID().toString()
                : correlationId.trim();
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
        if (configuredSecret != null && configuredSecret.trim().length() >= 32) {
            return configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
        }
        byte[] generated = new byte[32];
        new SecureRandom().nextBytes(generated);
        return generated;
    }
}
