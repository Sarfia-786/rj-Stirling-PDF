package stirling.software.SPDF.r17storage;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F17 Postgres/Object-Store Partitioning & Backup. */
public final class R17StorageModels {

    private R17StorageModels() {}

    public record CreatePartitionRequest(
            String logicalTable,
            Integer shardCount,
            String timeRangeKey,
            String storageTier,
            Integer retentionDays,
            String backupManifest,
            String backupChecksumSha256,
            String snapshotUri,
            Long bytesWritten,
            String idempotencyKey) {}

    public record UpdateBackupRequest(
            Long expectedVersion,
            String backupStatus,
            String backupManifest,
            String backupChecksumSha256,
            String snapshotUri,
            Long bytesWritten) {}

    public record StoragePartitionRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String logicalTable,
            int shardCount,
            int partitionBucket,
            String timeRangeKey,
            String storageTier,
            String backupChecksumSha256,
            int retentionDays,
            String backupStatus,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record BackupSnapshotRecord(
            String id,
            String partitionId,
            String tenantId,
            String snapshotUri,
            String backupChecksumSha256,
            boolean verified,
            String backupStatus,
            long bytesWritten,
            String recordedBy,
            Instant recordedAt) {}

    public record PartitionRouteResolution(
            String tenantId,
            String logicalTable,
            int shardCount,
            int partitionBucket,
            String timeRangeKey,
            String physicalPartitionName,
            String objectStorePrefix,
            String tenantHashSha256) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String partitionId,
            String operation,
            String principalId,
            long latencyMs,
            int statusCode,
            boolean degradedMode,
            String correlationId,
            String eventId,
            Instant recordedAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {}

    public record CreatePartitionOutcome(
            StoragePartitionRecord partition,
            BackupSnapshotRecord initialBackup,
            PartitionRouteResolution route,
            CloudEventEnvelope event,
            boolean replayed,
            long latencyMs) {}

    public record PartitionDetailOutcome(
            StoragePartitionRecord partition,
            List<BackupSnapshotRecord> backups,
            PartitionRouteResolution route,
            long latencyMs) {}

    public record UpdateBackupOutcome(
            StoragePartitionRecord partition,
            BackupSnapshotRecord backupSnapshot,
            CloudEventEnvelope event,
            long latencyMs) {}

    public record DeletePartitionOutcome(
            String deletedPartitionId,
            int deletedBackupCount,
            CloudEventEnvelope event,
            long latencyMs) {}
}
