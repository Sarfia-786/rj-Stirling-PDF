package stirling.software.SPDF.r78actionmig;

import java.time.Instant;
import java.util.Map;

/** Domain models and DTO records for R43-F78 (One-Click Adobe/Foxit Action Migrator). */
public final class R78ActionMigModels {

    public static final int MIN_STEP_COUNT = 1;
    public static final int MAX_STEP_COUNT = 200;

    private R78ActionMigModels() {}

    public enum SourceVendor {
        ADOBE_ACROBAT,
        FOXIT_EDITOR,
        NITRO_PDF,
        BLUEBEAM
    }

    public enum MigrationStatus {
        DRAFT,
        VALIDATED,
        MIGRATED,
        FAILED
    }

    public record ActionMigrationRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String migrationName,
            SourceVendor sourceVendor,
            int stepCount,
            boolean dryRunMode,
            boolean preserveMetadata,
            String migrationHmac,
            MigrationStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record ActionMigrationUsageRecord(
            String id,
            String tenantId,
            String migrationId,
            String operation,
            String actorId,
            String idempotencyKey,
            int stepCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CreateActionMigrationRequest(
            String idempotencyKey,
            String migrationName,
            SourceVendor sourceVendor,
            int stepCount,
            Boolean dryRunMode,
            Boolean preserveMetadata,
            Map<String, Object> actionsPayload) {}

    public record UpdateActionMigrationStatusRequest(
            MigrationStatus targetStatus, int expectedVersion) {}

    public record ActionMigrationResponse(
            String id,
            String tenantId,
            String idempotencyKey,
            String migrationName,
            SourceVendor sourceVendor,
            int stepCount,
            boolean dryRunMode,
            boolean preserveMetadata,
            String migrationHmac,
            MigrationStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt,
            String correlationId,
            boolean replayed) {

        public static ActionMigrationResponse fromRecord(
                ActionMigrationRecord record, String correlationId, boolean replayed) {
            return new ActionMigrationResponse(
                    record.id(),
                    record.tenantId(),
                    record.idempotencyKey(),
                    record.migrationName(),
                    record.sourceVendor(),
                    record.stepCount(),
                    record.dryRunMode(),
                    record.preserveMetadata(),
                    record.migrationHmac(),
                    record.status(),
                    record.payloadSha256(),
                    record.version(),
                    record.createdBy(),
                    record.createdAt(),
                    record.updatedAt(),
                    correlationId,
                    replayed);
        }
    }

    public record ErrorResponse(String code, String message, String correlationId) {}
}
