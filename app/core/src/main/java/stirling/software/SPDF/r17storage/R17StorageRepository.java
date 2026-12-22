package stirling.software.SPDF.r17storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r17storage.R17StorageModels.BackupSnapshotRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.StoragePartitionRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F17 storage partition catalog, cascading backup snapshots, and
 * immutable usage ledger, with a thread-safe in-memory fallback when no {@link DataSource} is
 * configured (such as isolated unit tests).
 */
@Repository
public class R17StorageRepository {

    public static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String CODE_VERSION_CONFLICT = "VERSION_CONFLICT";
    public static final String CODE_NOT_FOUND = "NOT_FOUND";

    private final DataSource dataSource;

    // Thread-safe in-memory fallback stores for no-DataSource execution
    private final ConcurrentHashMap<String, StoragePartitionRecord> partitionsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantIdempotency =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<BackupSnapshotRecord>>
            backupsByPartitionId = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> usageLedger =
            new CopyOnWriteArrayList<>();

    public record InsertPartitionResult(
            StoragePartitionRecord partition,
            BackupSnapshotRecord initialBackup,
            boolean replayed) {}

    public record DeleteResult(boolean deleted, int deletedBackupCount) {}

    public static class IdempotencyConflictException extends RuntimeException {
        public IdempotencyConflictException(String message) {
            super(message);
        }
    }

    public static class VersionConflictException extends RuntimeException {
        public VersionConflictException(String message) {
            super(message);
        }
    }

    public static class ResourceNotFoundException extends RuntimeException {
        public ResourceNotFoundException(String message) {
            super(message);
        }
    }

    @Autowired
    public R17StorageRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public R17StorageRepository() {
        this(null);
    }

    public InsertPartitionResult insertPartitionWithInitialBackup(
            StoragePartitionRecord candidate, BackupSnapshotRecord initialBackup) {
        if (dataSource != null) {
            return insertPartitionJdbc(candidate, initialBackup);
        }
        return insertPartitionInMemory(candidate, initialBackup);
    }

    public Optional<StoragePartitionRecord> findPartitionById(String tenantId, String id) {
        if (dataSource != null) {
            return findPartitionByIdJdbc(tenantId, id);
        }
        StoragePartitionRecord record = partitionsById.get(id);
        if (record == null || !record.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    public Optional<String> findPartitionOwnerTenant(String id) {
        if (dataSource != null) {
            return findPartitionOwnerTenantJdbc(id);
        }
        StoragePartitionRecord record = partitionsById.get(id);
        return record == null ? Optional.empty() : Optional.of(record.tenantId());
    }

    public List<StoragePartitionRecord> listPartitions(String tenantId) {
        if (dataSource != null) {
            return listPartitionsJdbc(tenantId);
        }
        return partitionsById.values().stream()
                .filter(p -> p.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(StoragePartitionRecord::createdAt).reversed())
                .toList();
    }

    public List<BackupSnapshotRecord> listBackupsForPartition(String tenantId, String partitionId) {
        if (dataSource != null) {
            return listBackupsJdbc(tenantId, partitionId);
        }
        List<BackupSnapshotRecord> snapshots = backupsByPartitionId.get(partitionId);
        if (snapshots == null) {
            return List.of();
        }
        return snapshots.stream()
                .filter(b -> b.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(BackupSnapshotRecord::recordedAt).reversed())
                .toList();
    }

    public StoragePartitionRecord updateBackupWithOptimisticLock(
            String tenantId,
            String partitionId,
            long expectedVersion,
            String backupStatus,
            String backupChecksumSha256,
            boolean degradedMode,
            Instant updatedAt,
            BackupSnapshotRecord snapshot) {
        if (dataSource != null) {
            return updateBackupJdbc(
                    tenantId,
                    partitionId,
                    expectedVersion,
                    backupStatus,
                    backupChecksumSha256,
                    degradedMode,
                    updatedAt,
                    snapshot);
        }
        return updateBackupInMemory(
                tenantId,
                partitionId,
                expectedVersion,
                backupStatus,
                backupChecksumSha256,
                degradedMode,
                updatedAt,
                snapshot);
    }

    public DeleteResult deletePartition(String tenantId, String partitionId) {
        if (dataSource != null) {
            return deletePartitionJdbc(tenantId, partitionId);
        }
        return deletePartitionInMemory(tenantId, partitionId);
    }

    public void appendUsageLedger(UsageLedgerRecord entry) {
        if (dataSource != null) {
            appendUsageLedgerJdbc(entry);
            return;
        }
        usageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsageLedger(String tenantId) {
        if (dataSource != null) {
            return listUsageLedgerJdbc(tenantId);
        }
        return usageLedger.stream()
                .filter(u -> u.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    // -------------------------------------------------------------------------
    // In-memory implementations (thread-safe fallback)
    // -------------------------------------------------------------------------

    private synchronized InsertPartitionResult insertPartitionInMemory(
            StoragePartitionRecord candidate, BackupSnapshotRecord initialBackup) {
        String idemKey = compositeIdemKey(candidate.tenantId(), candidate.idempotencyKey());
        String existingId = idByTenantIdempotency.get(idemKey);
        if (existingId != null) {
            StoragePartitionRecord existing = partitionsById.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                    throw new IdempotencyConflictException(
                            "Idempotency key already used with a divergent payload");
                }
                List<BackupSnapshotRecord> snaps =
                        backupsByPartitionId.getOrDefault(
                                existing.id(), new CopyOnWriteArrayList<>());
                BackupSnapshotRecord existingBackup =
                        snaps.isEmpty() ? initialBackup : snaps.get(0);
                return new InsertPartitionResult(existing, existingBackup, true);
            }
        }
        partitionsById.put(candidate.id(), candidate);
        idByTenantIdempotency.put(idemKey, candidate.id());
        CopyOnWriteArrayList<BackupSnapshotRecord> list = new CopyOnWriteArrayList<>();
        if (initialBackup != null) {
            list.add(initialBackup);
        }
        backupsByPartitionId.put(candidate.id(), list);
        return new InsertPartitionResult(candidate, initialBackup, false);
    }

    private synchronized StoragePartitionRecord updateBackupInMemory(
            String tenantId,
            String partitionId,
            long expectedVersion,
            String backupStatus,
            String backupChecksumSha256,
            boolean degradedMode,
            Instant updatedAt,
            BackupSnapshotRecord snapshot) {
        StoragePartitionRecord existing = partitionsById.get(partitionId);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            throw new ResourceNotFoundException("Storage partition not found: " + partitionId);
        }
        if (existing.version() != expectedVersion) {
            throw new VersionConflictException(
                    "Optimistic lock version mismatch: expected "
                            + expectedVersion
                            + " but found "
                            + existing.version());
        }
        StoragePartitionRecord updated =
                new StoragePartitionRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.logicalTable(),
                        existing.shardCount(),
                        existing.partitionBucket(),
                        existing.timeRangeKey(),
                        existing.storageTier(),
                        backupChecksumSha256,
                        existing.retentionDays(),
                        backupStatus,
                        degradedMode,
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        updatedAt);
        partitionsById.put(partitionId, updated);
        if (snapshot != null) {
            backupsByPartitionId
                    .computeIfAbsent(partitionId, k -> new CopyOnWriteArrayList<>())
                    .add(snapshot);
        }
        return updated;
    }

    private synchronized DeleteResult deletePartitionInMemory(String tenantId, String partitionId) {
        StoragePartitionRecord existing = partitionsById.get(partitionId);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return new DeleteResult(false, 0);
        }
        partitionsById.remove(partitionId);
        idByTenantIdempotency.remove(
                compositeIdemKey(existing.tenantId(), existing.idempotencyKey()));
        CopyOnWriteArrayList<BackupSnapshotRecord> removedBackups =
                backupsByPartitionId.remove(partitionId);
        int count = removedBackups == null ? 0 : removedBackups.size();
        return new DeleteResult(true, count);
    }

    // -------------------------------------------------------------------------
    // JDBC SQL implementations
    // -------------------------------------------------------------------------

    private InsertPartitionResult insertPartitionJdbc(
            StoragePartitionRecord candidate, BackupSnapshotRecord initialBackup) {
        String selectIdemSql =
                "SELECT id, tenant_id, idempotency_key, logical_table, shard_count, "
                        + "partition_bucket, time_range_key, storage_tier, backup_checksum_sha256, "
                        + "retention_days, backup_status, degraded_mode, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_storage_partition_catalog_f17 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        String insertPartitionSql =
                "INSERT INTO rj_stirling_pdf_storage_partition_catalog_f17 "
                        + "(id, tenant_id, idempotency_key, logical_table, shard_count, "
                        + "partition_bucket, time_range_key, storage_tier, backup_checksum_sha256, "
                        + "retention_days, backup_status, degraded_mode, payload_sha256, version, "
                        + "created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String insertBackupSql =
                "INSERT INTO rj_stirling_pdf_storage_backups_f17 "
                        + "(id, partition_id, tenant_id, snapshot_uri, backup_checksum_sha256, "
                        + "verified, backup_status, bytes_written, recorded_by, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<StoragePartitionRecord> existingOpt =
                        queryPartitionByTenantAndIdem(
                                conn,
                                selectIdemSql,
                                candidate.tenantId(),
                                candidate.idempotencyKey());
                if (existingOpt.isPresent()) {
                    StoragePartitionRecord existing = existingOpt.get();
                    if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                        conn.rollback();
                        throw new IdempotencyConflictException(
                                "Idempotency key already used with a divergent payload");
                    }
                    List<BackupSnapshotRecord> backups =
                            listBackupsJdbcWithConn(conn, existing.tenantId(), existing.id());
                    BackupSnapshotRecord first = backups.isEmpty() ? initialBackup : backups.get(0);
                    conn.commit();
                    return new InsertPartitionResult(existing, first, true);
                }

                try (PreparedStatement ps = conn.prepareStatement(insertPartitionSql)) {
                    ps.setString(1, candidate.id());
                    ps.setString(2, candidate.tenantId());
                    ps.setString(3, candidate.idempotencyKey());
                    ps.setString(4, candidate.logicalTable());
                    ps.setInt(5, candidate.shardCount());
                    ps.setInt(6, candidate.partitionBucket());
                    ps.setString(7, candidate.timeRangeKey());
                    ps.setString(8, candidate.storageTier());
                    ps.setString(9, candidate.backupChecksumSha256());
                    ps.setInt(10, candidate.retentionDays());
                    ps.setString(11, candidate.backupStatus());
                    ps.setBoolean(12, candidate.degradedMode());
                    ps.setString(13, candidate.payloadSha256());
                    ps.setLong(14, candidate.version());
                    ps.setString(15, candidate.createdBy());
                    ps.setTimestamp(16, Timestamp.from(candidate.createdAt()));
                    ps.setTimestamp(17, Timestamp.from(candidate.updatedAt()));
                    ps.executeUpdate();
                }

                if (initialBackup != null) {
                    insertBackupSnapshotWithConn(conn, insertBackupSql, initialBackup);
                }

                conn.commit();
                return new InsertPartitionResult(candidate, initialBackup, false);
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    Optional<StoragePartitionRecord> raced =
                            queryPartitionByTenantAndIdem(
                                    conn,
                                    selectIdemSql,
                                    candidate.tenantId(),
                                    candidate.idempotencyKey());
                    if (raced.isPresent()) {
                        StoragePartitionRecord existing = raced.get();
                        if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                            throw new IdempotencyConflictException(
                                    "Idempotency key already used with a divergent payload");
                        }
                        List<BackupSnapshotRecord> backups =
                                listBackupsJdbcWithConn(conn, existing.tenantId(), existing.id());
                        BackupSnapshotRecord first =
                                backups.isEmpty() ? initialBackup : backups.get(0);
                        return new InsertPartitionResult(existing, first, true);
                    }
                }
                throw new IllegalStateException("Failed to insert storage partition", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to acquire connection for partition insert", ex);
        }
    }

    private Optional<StoragePartitionRecord> findPartitionByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, logical_table, shard_count, "
                        + "partition_bucket, time_range_key, storage_tier, backup_checksum_sha256, "
                        + "retention_days, backup_status, degraded_mode, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_storage_partition_catalog_f17 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPartitionRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query storage partition by id", ex);
        }
    }

    private Optional<String> findPartitionOwnerTenantJdbc(String id) {
        String sql =
                "SELECT tenant_id FROM rj_stirling_pdf_storage_partition_catalog_f17 WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString("tenant_id")) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query partition owner tenant", ex);
        }
    }

    private List<StoragePartitionRecord> listPartitionsJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, logical_table, shard_count, "
                        + "partition_bucket, time_range_key, storage_tier, backup_checksum_sha256, "
                        + "retention_days, backup_status, degraded_mode, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_storage_partition_catalog_f17 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<StoragePartitionRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapPartitionRow(rs));
                }
            }
            return List.copyOf(out);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list storage partitions", ex);
        }
    }

    private List<BackupSnapshotRecord> listBackupsJdbc(String tenantId, String partitionId) {
        try (Connection conn = dataSource.getConnection()) {
            return listBackupsJdbcWithConn(conn, tenantId, partitionId);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list backup snapshots", ex);
        }
    }

    private List<BackupSnapshotRecord> listBackupsJdbcWithConn(
            Connection conn, String tenantId, String partitionId) throws SQLException {
        String sql =
                "SELECT id, partition_id, tenant_id, snapshot_uri, backup_checksum_sha256, "
                        + "verified, backup_status, bytes_written, recorded_by, recorded_at "
                        + "FROM rj_stirling_pdf_storage_backups_f17 "
                        + "WHERE partition_id = ? AND tenant_id = ? ORDER BY recorded_at DESC";
        List<BackupSnapshotRecord> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, partitionId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new BackupSnapshotRecord(
                                    rs.getString("id"),
                                    rs.getString("partition_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("snapshot_uri"),
                                    rs.getString("backup_checksum_sha256"),
                                    rs.getBoolean("verified"),
                                    rs.getString("backup_status"),
                                    rs.getLong("bytes_written"),
                                    rs.getString("recorded_by"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
        }
        return List.copyOf(out);
    }

    private StoragePartitionRecord updateBackupJdbc(
            String tenantId,
            String partitionId,
            long expectedVersion,
            String backupStatus,
            String backupChecksumSha256,
            boolean degradedMode,
            Instant updatedAt,
            BackupSnapshotRecord snapshot) {
        String updateSql =
                "UPDATE rj_stirling_pdf_storage_partition_catalog_f17 "
                        + "SET backup_status = ?, backup_checksum_sha256 = ?, degraded_mode = ?, "
                        + "version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        String insertBackupSql =
                "INSERT INTO rj_stirling_pdf_storage_backups_f17 "
                        + "(id, partition_id, tenant_id, snapshot_uri, backup_checksum_sha256, "
                        + "verified, backup_status, bytes_written, recorded_by, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, backupStatus);
                    ps.setString(2, backupChecksumSha256);
                    ps.setBoolean(3, degradedMode);
                    ps.setTimestamp(4, Timestamp.from(updatedAt));
                    ps.setString(5, partitionId);
                    ps.setString(6, tenantId);
                    ps.setLong(7, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }

                if (updatedRows == 0) {
                    conn.rollback();
                    Optional<StoragePartitionRecord> existing =
                            findPartitionByIdJdbc(tenantId, partitionId);
                    if (existing.isEmpty()) {
                        throw new ResourceNotFoundException(
                                "Storage partition not found: " + partitionId);
                    }
                    throw new VersionConflictException(
                            "Optimistic lock version mismatch: expected "
                                    + expectedVersion
                                    + " but found "
                                    + existing.get().version());
                }

                if (snapshot != null) {
                    insertBackupSnapshotWithConn(conn, insertBackupSql, snapshot);
                }

                conn.commit();
                return findPartitionByIdJdbc(tenantId, partitionId)
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "Updated partition disappeared: " + partitionId));
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to update backup outcome", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire connection for backup update", ex);
        }
    }

    private DeleteResult deletePartitionJdbc(String tenantId, String partitionId) {
        String countBackupsSql =
                "SELECT COUNT(*) FROM rj_stirling_pdf_storage_backups_f17 "
                        + "WHERE partition_id = ? AND tenant_id = ?";
        String deleteSql =
                "DELETE FROM rj_stirling_pdf_storage_partition_catalog_f17 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection()) {
            int backupCount = 0;
            try (PreparedStatement ps = conn.prepareStatement(countBackupsSql)) {
                ps.setString(1, partitionId);
                ps.setString(2, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        backupCount = rs.getInt(1);
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(deleteSql)) {
                ps.setString(1, partitionId);
                ps.setString(2, tenantId);
                int deleted = ps.executeUpdate();
                return new DeleteResult(deleted > 0, deleted > 0 ? backupCount : 0);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete storage partition", ex);
        }
    }

    private void appendUsageLedgerJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_storage_usage_f17 "
                        + "(id, tenant_id, partition_id, operation, principal_id, latency_ms, "
                        + "status_code, degraded_mode, correlation_id, event_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.partitionId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.principalId());
            ps.setLong(6, entry.latencyMs());
            ps.setInt(7, entry.statusCode());
            ps.setBoolean(8, entry.degradedMode());
            ps.setString(9, entry.correlationId());
            ps.setString(10, entry.eventId());
            ps.setTimestamp(11, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append usage ledger entry", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageLedgerJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, partition_id, operation, principal_id, latency_ms, "
                        + "status_code, degraded_mode, correlation_id, event_id, recorded_at "
                        + "FROM rj_stirling_pdf_storage_usage_f17 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC";
        List<UsageLedgerRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("partition_id"),
                                    rs.getString("operation"),
                                    rs.getString("principal_id"),
                                    rs.getLong("latency_ms"),
                                    rs.getInt("status_code"),
                                    rs.getBoolean("degraded_mode"),
                                    rs.getString("correlation_id"),
                                    rs.getString("event_id"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return List.copyOf(out);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query usage ledger", ex);
        }
    }

    private Optional<StoragePartitionRecord> queryPartitionByTenantAndIdem(
            Connection conn, String sql, String tenantId, String idempotencyKey)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPartitionRow(rs)) : Optional.empty();
            }
        }
    }

    private void insertBackupSnapshotWithConn(
            Connection conn, String sql, BackupSnapshotRecord snapshot) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, snapshot.id());
            ps.setString(2, snapshot.partitionId());
            ps.setString(3, snapshot.tenantId());
            ps.setString(4, snapshot.snapshotUri());
            ps.setString(5, snapshot.backupChecksumSha256());
            ps.setBoolean(6, snapshot.verified());
            ps.setString(7, snapshot.backupStatus());
            ps.setLong(8, snapshot.bytesWritten());
            ps.setString(9, snapshot.recordedBy());
            ps.setTimestamp(10, Timestamp.from(snapshot.recordedAt()));
            ps.executeUpdate();
        }
    }

    private static StoragePartitionRecord mapPartitionRow(ResultSet rs) throws SQLException {
        return new StoragePartitionRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("logical_table"),
                rs.getInt("shard_count"),
                rs.getInt("partition_bucket"),
                rs.getString("time_range_key"),
                rs.getString("storage_tier"),
                rs.getString("backup_checksum_sha256"),
                rs.getInt("retention_days"),
                rs.getString("backup_status"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        return state != null && state.startsWith("23");
    }

    private static String compositeIdemKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }
}
