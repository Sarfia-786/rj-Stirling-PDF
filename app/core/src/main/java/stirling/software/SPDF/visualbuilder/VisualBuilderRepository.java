package stirling.software.SPDF.visualbuilder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineAuditEntry;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.StoredPipelineRow;

/**
 * JDBC-backed repository for R43-F03 pipeline state and audit records with automatic DDL
 * initialization and a thread-safe in-memory JDBC mirror fallback when no DataSource bean is
 * active.
 */
@Repository
public class VisualBuilderRepository {

    private static final String DDL_STATE_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f03_state_f03 (
                id VARCHAR(128) PRIMARY KEY,
                tenant_id VARCHAR(128) NOT NULL,
                idempotency_key VARCHAR(256) NOT NULL,
                payload_sha256 VARCHAR(64) NOT NULL,
                state VARCHAR(32) NOT NULL,
                version BIGINT NOT NULL,
                lamport_clock BIGINT NOT NULL,
                dag_json TEXT NOT NULL,
                snapshot_json TEXT,
                audit_checksum VARCHAR(64) NOT NULL,
                degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                latency_ms BIGINT NOT NULL DEFAULT 0,
                deleted_at TIMESTAMP,
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                CONSTRAINT uq_rj_f03_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
            )
            """;

    private static final String DDL_AUDIT_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f03_audit_f03 (
                id VARCHAR(128) PRIMARY KEY,
                record_id VARCHAR(128) NOT NULL,
                tenant_id VARCHAR(128) NOT NULL,
                seq_no BIGINT NOT NULL,
                transition_state VARCHAR(64) NOT NULL,
                prev_checksum VARCHAR(64) NOT NULL,
                entry_checksum VARCHAR(64) NOT NULL,
                created_at TIMESTAMP NOT NULL,
                CONSTRAINT fk_rj_f03_audit_record
                    FOREIGN KEY (record_id)
                    REFERENCES rj_stirling_pdf_core_f03_state_f03 (id)
                    ON DELETE CASCADE,
                CONSTRAINT uq_rj_f03_audit_record_seq UNIQUE (record_id, seq_no)
            )
            """;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private volatile boolean schemaInitialized;
    private final Object mirrorLock = new Object();
    private final ConcurrentHashMap<String, StoredPipelineRow> mirrorRowsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> mirrorIdByTenantAndKey =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<PipelineAuditEntry>> mirrorAuditsByRecordId =
            new ConcurrentHashMap<>();
    private final Set<String> tombstonedRecordIds = ConcurrentHashMap.newKeySet();

    @Autowired
    public VisualBuilderRepository(ObjectProvider<DataSource> dataSourceProvider) {
        this.dataSourceProvider = dataSourceProvider;
    }

    public VisualBuilderRepository() {
        this.dataSourceProvider = null;
    }

    public static final class OptimisticLockConflictException extends RuntimeException {
        public OptimisticLockConflictException(String message) {
            super(message);
        }
    }

    public static final class IdempotencyConstraintException extends RuntimeException {
        public IdempotencyConstraintException(String message) {
            super(message);
        }
    }

    public Optional<StoredPipelineRow> findById(String tenantId, String id) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(id, "id must not be null");
        if (tombstonedRecordIds.contains(id)) {
            return Optional.empty();
        }
        DataSource ds = resolveDataSource();
        if (ds == null) {
            StoredPipelineRow row = mirrorRowsById.get(id);
            if (row == null || row.deletedAt() != null || !tenantId.equals(row.tenantId())) {
                return Optional.empty();
            }
            return Optional.of(row);
        }
        String sql =
                "SELECT id, tenant_id, idempotency_key, payload_sha256, state, version,"
                        + " lamport_clock, dag_json, snapshot_json, audit_checksum,"
                        + " degraded_fallback_used, latency_ms, deleted_at, created_at, updated_at"
                        + " FROM rj_stirling_pdf_core_f03_state_f03"
                        + " WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL";
        try (Connection conn = openInitializedConnection(ds);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query pipeline record by id", ex);
        }
    }

    public Optional<String> findOwnerTenant(String id) {
        Objects.requireNonNull(id, "id must not be null");
        if (tombstonedRecordIds.contains(id)) {
            return Optional.empty();
        }
        DataSource ds = resolveDataSource();
        if (ds == null) {
            StoredPipelineRow row = mirrorRowsById.get(id);
            if (row == null || row.deletedAt() != null) {
                return Optional.empty();
            }
            return Optional.of(row.tenantId());
        }
        String sql =
                "SELECT tenant_id FROM rj_stirling_pdf_core_f03_state_f03"
                        + " WHERE id = ? AND deleted_at IS NULL";
        try (Connection conn = openInitializedConnection(ds);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.ofNullable(rs.getString("tenant_id"));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to resolve pipeline owner tenant", ex);
        }
    }

    public Optional<StoredPipelineRow> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        DataSource ds = resolveDataSource();
        if (ds == null) {
            String id = mirrorIdByTenantAndKey.get(compositeKey(tenantId, idempotencyKey));
            if (id == null || tombstonedRecordIds.contains(id)) {
                return Optional.empty();
            }
            StoredPipelineRow row = mirrorRowsById.get(id);
            if (row == null || row.deletedAt() != null) {
                return Optional.empty();
            }
            return Optional.of(row);
        }
        String sql =
                "SELECT id, tenant_id, idempotency_key, payload_sha256, state, version,"
                        + " lamport_clock, dag_json, snapshot_json, audit_checksum,"
                        + " degraded_fallback_used, latency_ms, deleted_at, created_at, updated_at"
                        + " FROM rj_stirling_pdf_core_f03_state_f03"
                        + " WHERE tenant_id = ? AND idempotency_key = ? AND deleted_at IS NULL";
        try (Connection conn = openInitializedConnection(ds);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query pipeline by idempotency key", ex);
        }
    }

    public StoredPipelineRow insert(StoredPipelineRow row, PipelineAuditEntry initialAudit) {
        Objects.requireNonNull(row, "row must not be null");
        Objects.requireNonNull(initialAudit, "initialAudit must not be null");
        if (tombstonedRecordIds.contains(row.id())) {
            throw new IllegalStateException("Deleted pipeline id cannot be resurrected");
        }
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (mirrorLock) {
                if (tombstonedRecordIds.contains(row.id())) {
                    throw new IllegalStateException("Deleted pipeline id cannot be resurrected");
                }
                String key = compositeKey(row.tenantId(), row.idempotencyKey());
                if (mirrorIdByTenantAndKey.containsKey(key)) {
                    throw new IdempotencyConstraintException(
                            "Duplicate (tenant_id, idempotency_key)");
                }
                mirrorRowsById.put(row.id(), row);
                mirrorIdByTenantAndKey.put(key, row.id());
                List<PipelineAuditEntry> audits = new ArrayList<>();
                audits.add(initialAudit);
                mirrorAuditsByRecordId.put(row.id(), audits);
                return row;
            }
        }
        String insertStateSql =
                "INSERT INTO rj_stirling_pdf_core_f03_state_f03 ("
                        + "id, tenant_id, idempotency_key, payload_sha256, state, version,"
                        + " lamport_clock, dag_json, snapshot_json, audit_checksum,"
                        + " degraded_fallback_used, latency_ms, deleted_at, created_at, updated_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String insertAuditSql =
                "INSERT INTO rj_stirling_pdf_core_f03_audit_f03 ("
                        + "id, record_id, tenant_id, seq_no, transition_state, prev_checksum,"
                        + " entry_checksum, created_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = openInitializedConnection(ds)) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement psState = conn.prepareStatement(insertStateSql);
                    PreparedStatement psAudit = conn.prepareStatement(insertAuditSql)) {
                psState.setString(1, row.id());
                psState.setString(2, row.tenantId());
                psState.setString(3, row.idempotencyKey());
                psState.setString(4, row.payloadSha256());
                psState.setString(5, row.state());
                psState.setLong(6, row.version());
                psState.setLong(7, row.lamportClock());
                psState.setString(8, row.dagJson());
                psState.setString(9, row.snapshotJson());
                psState.setString(10, row.auditChecksum());
                psState.setBoolean(11, row.degradedFallbackUsed());
                psState.setLong(12, row.latencyMs());
                psState.setTimestamp(
                        13, row.deletedAt() == null ? null : Timestamp.from(row.deletedAt()));
                psState.setTimestamp(14, Timestamp.from(row.createdAt()));
                psState.setTimestamp(15, Timestamp.from(row.updatedAt()));
                psState.executeUpdate();

                bindAuditInsert(psAudit, initialAudit);
                psAudit.executeUpdate();
                conn.commit();
                return row;
            } catch (SQLException ex) {
                rollbackQuietly(conn);
                if (isUniqueConstraintViolation(ex)) {
                    throw new IdempotencyConstraintException(
                            "Duplicate (tenant_id, idempotency_key)");
                }
                throw ex;
            } finally {
                restoreAutoCommit(conn, previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert pipeline record", ex);
        }
    }

    public StoredPipelineRow updateWithOptimisticLock(
            StoredPipelineRow updated, long expectedVersion, PipelineAuditEntry auditEntry) {
        Objects.requireNonNull(updated, "updated must not be null");
        Objects.requireNonNull(auditEntry, "auditEntry must not be null");
        if (tombstonedRecordIds.contains(updated.id())) {
            throw new OptimisticLockConflictException("Pipeline record was deleted");
        }
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (mirrorLock) {
                StoredPipelineRow current = mirrorRowsById.get(updated.id());
                if (current == null
                        || current.deletedAt() != null
                        || !current.tenantId().equals(updated.tenantId())) {
                    throw new OptimisticLockConflictException(
                            "Pipeline record no longer available for update");
                }
                if (current.version() != expectedVersion) {
                    throw new OptimisticLockConflictException(
                            "Version conflict: expected "
                                    + expectedVersion
                                    + " but current is "
                                    + current.version());
                }
                mirrorRowsById.put(updated.id(), updated);
                mirrorAuditsByRecordId
                        .computeIfAbsent(updated.id(), k -> new ArrayList<>())
                        .add(auditEntry);
                return updated;
            }
        }
        String updateSql =
                "UPDATE rj_stirling_pdf_core_f03_state_f03 SET"
                        + " state = ?, version = ?, lamport_clock = ?, dag_json = ?,"
                        + " snapshot_json = ?, audit_checksum = ?, degraded_fallback_used = ?,"
                        + " latency_ms = ?, updated_at = ?"
                        + " WHERE id = ? AND tenant_id = ? AND version = ? AND deleted_at IS NULL";
        String insertAuditSql =
                "INSERT INTO rj_stirling_pdf_core_f03_audit_f03 ("
                        + "id, record_id, tenant_id, seq_no, transition_state, prev_checksum,"
                        + " entry_checksum, created_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = openInitializedConnection(ds)) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement psUpdate = conn.prepareStatement(updateSql);
                    PreparedStatement psAudit = conn.prepareStatement(insertAuditSql)) {
                psUpdate.setString(1, updated.state());
                psUpdate.setLong(2, updated.version());
                psUpdate.setLong(3, updated.lamportClock());
                psUpdate.setString(4, updated.dagJson());
                psUpdate.setString(5, updated.snapshotJson());
                psUpdate.setString(6, updated.auditChecksum());
                psUpdate.setBoolean(7, updated.degradedFallbackUsed());
                psUpdate.setLong(8, updated.latencyMs());
                psUpdate.setTimestamp(9, Timestamp.from(updated.updatedAt()));
                psUpdate.setString(10, updated.id());
                psUpdate.setString(11, updated.tenantId());
                psUpdate.setLong(12, expectedVersion);

                int updatedRows = psUpdate.executeUpdate();
                if (updatedRows == 0) {
                    rollbackQuietly(conn);
                    throw new OptimisticLockConflictException(
                            "Optimistic lock failed for pipeline "
                                    + updated.id()
                                    + " at expectedVersion="
                                    + expectedVersion);
                }

                bindAuditInsert(psAudit, auditEntry);
                psAudit.executeUpdate();
                conn.commit();
                return updated;
            } catch (SQLException ex) {
                rollbackQuietly(conn);
                throw ex;
            } finally {
                restoreAutoCommit(conn, previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update pipeline record", ex);
        }
    }

    public boolean deleteCascade(String tenantId, String id) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(id, "id must not be null");
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (mirrorLock) {
                StoredPipelineRow current = mirrorRowsById.get(id);
                if (current == null
                        || current.deletedAt() != null
                        || !tenantId.equals(current.tenantId())) {
                    return false;
                }
                tombstonedRecordIds.add(id);
                mirrorRowsById.remove(id);
                mirrorIdByTenantAndKey.remove(compositeKey(tenantId, current.idempotencyKey()));
                mirrorAuditsByRecordId.remove(id);
                return true;
            }
        }
        String softMarkSql =
                "UPDATE rj_stirling_pdf_core_f03_state_f03 SET deleted_at = ?, state = 'DELETED'"
                        + " WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL";
        String deleteAuditSql =
                "DELETE FROM rj_stirling_pdf_core_f03_audit_f03 WHERE record_id = ? AND tenant_id = ?";
        String deleteStateSql =
                "DELETE FROM rj_stirling_pdf_core_f03_state_f03 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = openInitializedConnection(ds)) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement psSoft = conn.prepareStatement(softMarkSql);
                    PreparedStatement psAudit = conn.prepareStatement(deleteAuditSql);
                    PreparedStatement psState = conn.prepareStatement(deleteStateSql)) {
                psSoft.setTimestamp(1, Timestamp.from(Instant.now()));
                psSoft.setString(2, id);
                psSoft.setString(3, tenantId);
                int marked = psSoft.executeUpdate();
                if (marked == 0) {
                    rollbackQuietly(conn);
                    return false;
                }
                psAudit.setString(1, id);
                psAudit.setString(2, tenantId);
                psAudit.executeUpdate();

                psState.setString(1, id);
                psState.setString(2, tenantId);
                psState.executeUpdate();

                conn.commit();
                tombstonedRecordIds.add(id);
                return true;
            } catch (SQLException ex) {
                rollbackQuietly(conn);
                throw ex;
            } finally {
                restoreAutoCommit(conn, previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to cascade delete pipeline record", ex);
        }
    }

    public List<PipelineAuditEntry> findAuditEntries(String tenantId, String recordId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recordId, "recordId must not be null");
        if (tombstonedRecordIds.contains(recordId)) {
            return List.of();
        }
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (mirrorLock) {
                List<PipelineAuditEntry> entries = mirrorAuditsByRecordId.get(recordId);
                if (entries == null || entries.isEmpty()) {
                    return List.of();
                }
                return entries.stream()
                        .filter(e -> tenantId.equals(e.tenantId()))
                        .sorted(Comparator.comparingLong(PipelineAuditEntry::seqNo))
                        .toList();
            }
        }
        String sql =
                "SELECT id, record_id, tenant_id, seq_no, transition_state, prev_checksum,"
                        + " entry_checksum, created_at"
                        + " FROM rj_stirling_pdf_core_f03_audit_f03"
                        + " WHERE record_id = ? AND tenant_id = ? ORDER BY seq_no ASC";
        try (Connection conn = openInitializedConnection(ds);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, recordId);
            ps.setString(2, tenantId);
            List<PipelineAuditEntry> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapAudit(rs));
                }
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query pipeline audit entries", ex);
        }
    }

    public long countActiveByTenant(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        DataSource ds = resolveDataSource();
        if (ds == null) {
            return mirrorRowsById.values().stream()
                    .filter(r -> tenantId.equals(r.tenantId()) && r.deletedAt() == null)
                    .count();
        }
        String sql =
                "SELECT COUNT(*) FROM rj_stirling_pdf_core_f03_state_f03"
                        + " WHERE tenant_id = ? AND deleted_at IS NULL";
        try (Connection conn = openInitializedConnection(ds);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to count active pipelines", ex);
        }
    }

    public long countAuditByTenant(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (mirrorLock) {
                return mirrorAuditsByRecordId.values().stream()
                        .flatMap(List::stream)
                        .filter(e -> tenantId.equals(e.tenantId()))
                        .count();
            }
        }
        String sql = "SELECT COUNT(*) FROM rj_stirling_pdf_core_f03_audit_f03 WHERE tenant_id = ?";
        try (Connection conn = openInitializedConnection(ds);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to count audit entries", ex);
        }
    }

    private DataSource resolveDataSource() {
        return dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
    }

    private Connection openInitializedConnection(DataSource ds) throws SQLException {
        Connection conn = ds.getConnection();
        try {
            if (!schemaInitialized) {
                initializeSchema(conn);
            }
            return conn;
        } catch (SQLException ex) {
            try {
                conn.close();
            } catch (SQLException closeError) {
                ex.addSuppressed(closeError);
            }
            throw ex;
        }
    }

    private synchronized void initializeSchema(Connection conn) throws SQLException {
        if (schemaInitialized) {
            return;
        }
        try (Statement stmt = conn.createStatement()) {
            try {
                stmt.execute(
                        """
                        SELECT pipeline.id, audit.id
                          FROM rj_stirling_pdf_core_f03_state_f03 pipeline
                          CROSS JOIN rj_stirling_pdf_core_f03_audit_f03 audit
                         WHERE 1 = 0
                        """);
            } catch (SQLException probeFailure) {
                String state = probeFailure.getSQLState();
                // Only a missing table can trigger the local schema bootstrap.
                if (!"42P01".equals(state) && !"42S02".equals(state) && !"42S04".equals(state)) {
                    throw probeFailure;
                }
                stmt.execute(DDL_STATE_TABLE);
                stmt.execute(DDL_AUDIT_TABLE);
            }
            schemaInitialized = true;
        }
    }

    private static void bindAuditInsert(PreparedStatement ps, PipelineAuditEntry entry)
            throws SQLException {
        ps.setString(1, entry.id());
        ps.setString(2, entry.recordId());
        ps.setString(3, entry.tenantId());
        ps.setLong(4, entry.seqNo());
        ps.setString(5, entry.transitionState());
        ps.setString(6, entry.prevChecksum());
        ps.setString(7, entry.entryChecksum());
        ps.setTimestamp(8, Timestamp.from(entry.createdAt()));
    }

    private static StoredPipelineRow mapRow(ResultSet rs) throws SQLException {
        Timestamp deletedTs = rs.getTimestamp("deleted_at");
        return new StoredPipelineRow(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getLong("lamport_clock"),
                rs.getString("dag_json"),
                rs.getString("snapshot_json"),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                deletedTs == null ? null : deletedTs.toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static PipelineAuditEntry mapAudit(ResultSet rs) throws SQLException {
        return new PipelineAuditEntry(
                rs.getString("id"),
                rs.getString("record_id"),
                rs.getString("tenant_id"),
                rs.getLong("seq_no"),
                rs.getString("transition_state"),
                rs.getString("prev_checksum"),
                rs.getString("entry_checksum"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static String compositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        return state != null && state.startsWith("23");
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Preserve primary exception
        }
    }

    private static void restoreAutoCommit(Connection conn, boolean previous) {
        try {
            conn.setAutoCommit(previous);
        } catch (SQLException ignored) {
            // Connection closing immediately
        }
    }
}
