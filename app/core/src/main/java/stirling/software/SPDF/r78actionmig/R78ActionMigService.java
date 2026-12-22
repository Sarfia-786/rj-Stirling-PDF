package stirling.software.SPDF.r78actionmig;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationResponse;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationUsageRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.CreateActionMigrationRequest;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.MigrationStatus;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.UpdateActionMigrationStatusRequest;

import tools.jackson.databind.ObjectMapper;

/** Business service for R43-F78 One-Click Adobe/Foxit Action Migrator. */
@Service
public class R78ActionMigService {

    private static final int DEFAULT_LIST_LIMIT = 50;
    private static final int MAX_LIST_LIMIT = 200;

    private final R78ActionMigRepository repository;
    private final ObjectMapper objectMapper;
    private final String hmacSecret;

    @Autowired
    public R78ActionMigService(
            R78ActionMigRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r78.hmac-secret:stirling-r78-default-signing-key}")
                    String hmacSecret) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.hmacSecret = hmacSecret;
    }

    public ActionMigrationResponse createMigration(
            String tenantId,
            String actorId,
            String correlationId,
            CreateActionMigrationRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(actorId, "actorId");
        requireNonBlank(correlationId, "correlationId");
        if (request == null) {
            throw new ValidationException("Request body must not be null");
        }
        requireNonBlank(request.idempotencyKey(), "idempotencyKey");
        requireNonBlank(request.migrationName(), "migrationName");
        if (request.sourceVendor() == null) {
            throw new ValidationException("sourceVendor is required");
        }
        if (request.stepCount() < R78ActionMigModels.MIN_STEP_COUNT
                || request.stepCount() > R78ActionMigModels.MAX_STEP_COUNT) {
            throw new ValidationException(
                    "stepCount must be between "
                            + R78ActionMigModels.MIN_STEP_COUNT
                            + " and "
                            + R78ActionMigModels.MAX_STEP_COUNT);
        }

        Optional<ActionMigrationRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, request.idempotencyKey().trim());
        if (existing.isPresent()) {
            ActionMigrationRecord record = existing.get();
            recordUsage(
                    tenantId,
                    record.id(),
                    "CREATE_MIGRATION",
                    actorId,
                    record.idempotencyKey(),
                    record.stepCount(),
                    200,
                    "IDEMPOTENT_REPLAY",
                    correlationId);
            return ActionMigrationResponse.fromRecord(record, correlationId, true);
        }

        boolean dryRunMode = request.dryRunMode() == null || request.dryRunMode();
        boolean preserveMetadata = request.preserveMetadata() == null || request.preserveMetadata();
        String canonicalJson = serializePayload(request.actionsPayload());
        String payloadSha256 = sha256Hex(canonicalJson);
        String id = UUID.randomUUID().toString();
        String migrationHmac =
                hmacSha256Hex(
                        tenantId
                                + "|"
                                + id
                                + "|"
                                + request.sourceVendor().name()
                                + "|"
                                + request.stepCount()
                                + "|"
                                + payloadSha256);
        Instant now = Instant.now();

        ActionMigrationRecord record =
                new ActionMigrationRecord(
                        id,
                        tenantId,
                        request.idempotencyKey().trim(),
                        request.migrationName().trim(),
                        request.sourceVendor(),
                        request.stepCount(),
                        dryRunMode,
                        preserveMetadata,
                        migrationHmac,
                        MigrationStatus.DRAFT,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        repository.insert(record);
        recordUsage(
                tenantId,
                record.id(),
                "CREATE_MIGRATION",
                actorId,
                record.idempotencyKey(),
                record.stepCount(),
                201,
                "MIGRATION_CREATED",
                correlationId);
        return ActionMigrationResponse.fromRecord(record, correlationId, false);
    }

    public ActionMigrationResponse getMigration(
            String tenantId, String id, String actorId, String correlationId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(id, "id");
        ActionMigrationRecord record =
                repository
                        .findByIdAndTenant(id, tenantId)
                        .orElseThrow(
                                () -> new NotFoundException("Action migration not found: " + id));
        recordUsage(
                tenantId,
                record.id(),
                "GET_MIGRATION",
                actorId,
                record.idempotencyKey(),
                record.stepCount(),
                200,
                "MIGRATION_READ",
                correlationId);
        return ActionMigrationResponse.fromRecord(record, correlationId, false);
    }

    public List<ActionMigrationResponse> listMigrations(
            String tenantId, MigrationStatus statusFilter, Integer limit, String correlationId) {
        requireNonBlank(tenantId, "tenantId");
        int boundedLimit = normalizeLimit(limit);
        return repository.listByTenant(tenantId, statusFilter, boundedLimit).stream()
                .map(record -> ActionMigrationResponse.fromRecord(record, correlationId, false))
                .toList();
    }

    public ActionMigrationResponse transitionStatus(
            String tenantId,
            String id,
            String actorId,
            String correlationId,
            UpdateActionMigrationStatusRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(id, "id");
        if (request == null || request.targetStatus() == null) {
            throw new ValidationException("targetStatus is required");
        }
        ActionMigrationRecord current =
                repository
                        .findByIdAndTenant(id, tenantId)
                        .orElseThrow(
                                () -> new NotFoundException("Action migration not found: " + id));

        if (!isTransitionAllowed(current.status(), request.targetStatus())) {
            throw new ConflictException(
                    "Invalid status transition from "
                            + current.status()
                            + " to "
                            + request.targetStatus());
        }

        Instant now = Instant.now();
        boolean updated =
                repository.updateStatusWithVersion(
                        id, tenantId, request.targetStatus(), request.expectedVersion(), now);
        if (!updated) {
            throw new ConflictException(
                    "Optimistic locking conflict for migration "
                            + id
                            + " at expectedVersion "
                            + request.expectedVersion());
        }

        ActionMigrationRecord refreshed =
                repository
                        .findByIdAndTenant(id, tenantId)
                        .orElseThrow(
                                () -> new NotFoundException("Action migration not found: " + id));
        recordUsage(
                tenantId,
                refreshed.id(),
                "TRANSITION_STATUS",
                actorId,
                refreshed.idempotencyKey(),
                refreshed.stepCount(),
                200,
                "STATUS_" + refreshed.status().name(),
                correlationId);
        return ActionMigrationResponse.fromRecord(refreshed, correlationId, false);
    }

    public void deleteMigration(String tenantId, String id) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(id, "id");
        boolean deleted = repository.deleteByIdAndTenant(id, tenantId);
        if (!deleted) {
            throw new NotFoundException("Action migration not found: " + id);
        }
    }

    public List<ActionMigrationUsageRecord> listUsage(
            String tenantId, String migrationId, Integer limit) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(migrationId, "migrationId");
        repository
                .findByIdAndTenant(migrationId, tenantId)
                .orElseThrow(
                        () -> new NotFoundException("Action migration not found: " + migrationId));
        return repository.listUsageByMigration(migrationId, tenantId, normalizeLimit(limit));
    }

    private boolean isTransitionAllowed(MigrationStatus from, MigrationStatus to) {
        return switch (from) {
            case DRAFT -> to == MigrationStatus.VALIDATED || to == MigrationStatus.FAILED;
            case VALIDATED -> to == MigrationStatus.MIGRATED || to == MigrationStatus.FAILED;
            case FAILED -> to == MigrationStatus.DRAFT;
            case MIGRATED -> false;
        };
    }

    private void recordUsage(
            String tenantId,
            String migrationId,
            String operation,
            String actorId,
            String idempotencyKey,
            int stepCount,
            int httpStatus,
            String eventType,
            String correlationId) {
        repository.insertUsage(
                new ActionMigrationUsageRecord(
                        UUID.randomUUID().toString(),
                        tenantId,
                        migrationId,
                        operation,
                        actorId,
                        idempotencyKey,
                        stepCount,
                        httpStatus,
                        eventType,
                        correlationId,
                        Instant.now()));
    }

    private String serializePayload(Map<String, Object> actionsPayload) {
        try {
            return objectMapper.writeValueAsString(
                    actionsPayload == null ? Map.of() : actionsPayload);
        } catch (Exception ex) {
            throw new ValidationException("Failed to serialize actionsPayload", ex);
        }
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec keySpec =
                    new SecretKeySpec(hmacSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(keySpec);
            byte[] signature = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(signature);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("HmacSHA256 calculation failed", ex);
        }
    }

    private int normalizeLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIST_LIMIT;
        }
        return Math.min(limit, MAX_LIST_LIMIT);
    }

    private void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new ValidationException(fieldName + " must not be blank");
        }
    }

    public static class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }

        public ValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }
}
