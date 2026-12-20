package stirling.software.SPDF.r22rebac;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r22rebac.R22RebacModels.RebacAuditTransition;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacDecisionRecord;

/**
 * JDBC-backed repository for R22 Authzed ReBAC reliability incidents and cascading audit trail
 * entries, with automatic DDL initialization and a thread-safe in-memory store when no DataSource
 * bean is active.
 */
@Repository
public class R22RebacRepository {

    private static final String DDL_INCIDENTS =
            "CREATE TABLE IF NOT EXISTS rj_stirling_pdf_reliability_incidents_f09 ("
                    + "id VARCHAR(64) PRIMARY KEY, "
                    + "tenant_id VARCHAR(128) NOT NULL, "
                    + "idempotency_key VARCHAR(128) NOT NULL, "
                    + "payload_sha256 VARCHAR(64) NOT NULL, "
                    + "state VARCHAR(32) NOT NULL, "
                    + "version BIGINT NOT NULL, "
                    + "object_type VARCHAR(128) NOT NULL, "
                    + "object_id VARCHAR(256) NOT NULL, "
                    + "relation VARCHAR(64) NOT NULL, "
                    + "subject_id VARCHAR(256) NOT NULL, "
                    + "allowed BOOLEAN NOT NULL, "
                    + "zed_token VARCHAR(512) NOT NULL, "
                    + "tokens_remaining INT NOT NULL, "
                    + "audit_checksum VARCHAR(64) NOT NULL, "
                    + "degraded_fallback_used BOOLEAN NOT NULL, "
                    + "latency_ms BIGINT NOT NULL, "
                    + "created_at TIMESTAMP NOT NULL, "
                    + "updated_at TIMESTAMP NOT NULL, "
                    + "CONSTRAINT uq_rj_f09_tenant_idempotency UNIQUE (tenant_id, idempotency_key))";

    private static final String DDL_AUDIT =
            "CREATE TABLE IF NOT EXISTS rj_stirling_pdf_reliability_audit_f09 ("
                    + "audit_id VARCHAR(64) PRIMARY KEY, "
                    + "incident_id VARCHAR(64) NOT NULL, "
                    + "tenant_id VARCHAR(128) NOT NULL, "
                    + "from_state VARCHAR(32), "
                    + "to_state VARCHAR(32) NOT NULL, "
                    + "actor_id VARCHAR(256) NOT NULL, "
                    + "event_type VARCHAR(128) NOT NULL, "
                    + "reason VARCHAR(512), "
                    + "previous_checksum VARCHAR(64) NOT NULL, "
                    + "entry_checksum VARCHAR(64) NOT NULL, "
                    + "occurred_at TIMESTAMP NOT NULL, "
                    + "CONSTRAINT fk_rj_f09_audit_incident FOREIGN KEY (incident_id) "
                    + "REFERENCES rj_stirling_pdf_reliability_incidents_f09 (id) ON DELETE CASCADE)";

    private final DataSource dataSource;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);
    private final ReentrantReadWriteLock memoryLock = new ReentrantReadWriteLock();
    private final ConcurrentHashMap<String, RebacDecisionRecord> recordsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantAndKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<RebacAuditTransition>> auditsByIncidentId =
            new ConcurrentHashMap<>();

    @Autowired
    public R22RebacRepository(ObjectProvider<DataSource> dataSourceProvider) {
        this(dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable());
    }

    public R22RebacRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public Optional<RebacDecisionRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            return findByTenantAndIdempotencyKeyJdbc(tenantId, idempotencyKey);
        }
        memoryLock.readLock().lock();
        try {
            String id = idByTenantAndKey.get(compositeKey(tenantId, idempotencyKey));
            if (id == null) {
                return Optional.empty();
            }
            RebacDecisionRecord record = recordsById.get(id);
            if (record == null) {
                return Optional.empty();
            }
            List<RebacAuditTransition> trail = auditsByIncidentId.getOrDefault(id, List.of());
            return Optional.of(record.withAuditTrail(trail));
        } finally {
            memoryLock.readLock().unlock();
        }
    }

    public Optional<RebacDecisionRecord> findById(String id) {
        if (dataSource != null) {
            return findByIdJdbc(id);
        }
        memoryLock.readLock().lock();
        try {
            RebacDecisionRecord record = recordsById.get(id);
            if (record == null) {
                return Optional.empty();
            }
            List<RebacAuditTransition> trail = auditsByIncidentId.getOrDefault(id, List.of());
            return Optional.of(record.withAuditTrail(trail));
        } finally {
            memoryLock.readLock().unlock();
        }
    }

    public RebacDecisionRecord saveNew(
            RebacDecisionRecord record, RebacAuditTransition initialAudit) {
        if (dataSource != null) {
            return saveNewJdbc(record, initialAudit);
        }
        memoryLock.writeLock().lock();
        try {
            String key = compositeKey(record.tenantId(), record.idempotencyKey());
            if (idByTenantAndKey.containsKey(key)) {
                throw new DuplicateIdempotencyKeyException(
                        "Duplicate (tenant_id, idempotency_key) constraint violation");
            }
            List<RebacAuditTransition> trail = new ArrayList<>();
            trail.add(initialAudit);
            RebacDecisionRecord stored = record.withAuditTrail(trail);
            recordsById.put(record.id(), stored);
            idByTenantAndKey.put(key, record.id());
            auditsByIncidentId.put(record.id(), trail);
            return stored;
        } finally {
            memoryLock.writeLock().unlock();
        }
    }

    public RebacDecisionRecord updateWithOptimisticLock(
            RebacDecisionRecord updated,
            long expectedVersion,
            RebacAuditTransition auditTransition) {
        if (dataSource != null) {
            return updateWithOptimisticLockJdbc(updated, expectedVersion, auditTransition);
        }
        memoryLock.writeLock().lock();
        try {
            RebacDecisionRecord existing = recordsById.get(updated.id());
            if (existing == null || !existing.tenantId().equals(updated.tenantId())) {
                throw new OptimisticLockConflictException(
                        "Record not found or tenant mismatch during optimistic update");
            }
            if (existing.version() != expectedVersion) {
                throw new OptimisticLockConflictException(
                        "Optimistic lock conflict: expected version "
                                + expectedVersion
                                + " but current version is "
                                + existing.version());
            }
            List<RebacAuditTransition> trail =
                    new ArrayList<>(auditsByIncidentId.getOrDefault(updated.id(), List.of()));
            trail.add(auditTransition);
            RebacDecisionRecord stored = updated.withAuditTrail(trail);
            recordsById.put(updated.id(), stored);
            auditsByIncidentId.put(updated.id(), trail);
            return stored;
        } finally {
            memoryLock.writeLock().unlock();
        }
    }

    public boolean deleteCascade(String id, String tenantId) {
        if (dataSource != null) {
            return deleteCascadeJdbc(id, tenantId);
        }
        memoryLock.writeLock().lock();
        try {
            RebacDecisionRecord existing = recordsById.get(id);
            if (existing == null || !existing.tenantId().equals(tenantId)) {
                return false;
            }
            recordsById.remove(id);
            idByTenantAndKey.remove(compositeKey(existing.tenantId(), existing.idempotencyKey()));
            auditsByIncidentId.remove(id);
            return true;
        } finally {
            memoryLock.writeLock().unlock();
        }
    }

    public List<RebacAuditTransition> findAuditTrail(String incidentId, String tenantId) {
        if (dataSource != null) {
            return findAuditTrailJdbc(incidentId, tenantId);
        }
        memoryLock.readLock().lock();
        try {
            RebacDecisionRecord existing = recordsById.get(incidentId);
            if (existing == null || !existing.tenantId().equals(tenantId)) {
                return List.of();
            }
            return List.copyOf(auditsByIncidentId.getOrDefault(incidentId, List.of()));
        } finally {
            memoryLock.readLock().unlock();
        }
    }

    private void ensureSchemaInitialized(Connection conn) throws SQLException {
        if (schemaInitialized.get()) {
            return;
        }
        synchronized (schemaInitialized) {
            if (schemaInitialized.get()) {
                return;
            }
            try (Statement st = conn.createStatement()) {
                st.execute(DDL_INCIDENTS);
                st.execute(DDL_AUDIT);
            }
            schemaInitialized.set(true);
        }
    }

    private Optional<RebacDecisionRecord> findByTenantAndIdempotencyKeyJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, payload_sha256, state, version, "
                        + "object_type, object_id, relation, subject_id, allowed, zed_token, "
                        + "tokens_remaining, audit_checksum, degraded_fallback_used, latency_ms, "
                        + "created_at, updated_at "
                        + "FROM rj_stirling_pdf_reliability_incidents_f09 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection()) {
            ensureSchemaInitialized(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, tenantId);
                ps.setString(2, idempotencyKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    RebacDecisionRecord base = mapRecord(rs);
                    List<RebacAuditTransition> trail =
                            loadAuditTrail(conn, base.id(), base.tenantId());
                    return Optional.of(base.withAuditTrail(trail));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to query ReBAC decision by idempotency key", ex);
        }
    }

    private Optional<RebacDecisionRecord> findByIdJdbc(String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, payload_sha256, state, version, "
                        + "object_type, object_id, relation, subject_id, allowed, zed_token, "
                        + "tokens_remaining, audit_checksum, degraded_fallback_used, latency_ms, "
                        + "created_at, updated_at "
                        + "FROM rj_stirling_pdf_reliability_incidents_f09 "
                        + "WHERE id = ?";
        try (Connection conn = dataSource.getConnection()) {
            ensureSchemaInitialized(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    RebacDecisionRecord base = mapRecord(rs);
                    List<RebacAuditTransition> trail =
                            loadAuditTrail(conn, base.id(), base.tenantId());
                    return Optional.of(base.withAuditTrail(trail));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query ReBAC decision by id", ex);
        }
    }

    private RebacDecisionRecord saveNewJdbc(
            RebacDecisionRecord record, RebacAuditTransition initialAudit) {
        String insertIncident =
                "INSERT INTO rj_stirling_pdf_reliability_incidents_f09 ("
                        + "id, tenant_id, idempotency_key, payload_sha256, state, version, "
                        + "object_type, object_id, relation, subject_id, allowed, zed_token, "
                        + "tokens_remaining, audit_checksum, degraded_fallback_used, latency_ms, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            ensureSchemaInitialized(conn);
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(insertIncident)) {
                    ps.setString(1, record.id());
                    ps.setString(2, record.tenantId());
                    ps.setString(3, record.idempotencyKey());
                    ps.setString(4, record.payloadSha256());
                    ps.setString(5, record.state());
                    ps.setLong(6, record.version());
                    ps.setString(7, record.objectType());
                    ps.setString(8, record.objectId());
                    ps.setString(9, record.relation());
                    ps.setString(10, record.subjectId());
                    ps.setBoolean(11, record.allowed());
                    ps.setString(12, record.zedToken());
                    ps.setInt(13, record.tokensRemaining());
                    ps.setString(14, record.auditChecksum());
                    ps.setBoolean(15, record.degradedFallbackUsed());
                    ps.setLong(16, record.latencyMs());
                    ps.setTimestamp(17, Timestamp.from(record.createdAt()));
                    ps.setTimestamp(18, Timestamp.from(record.updatedAt()));
                    ps.executeUpdate();
                }
                insertAuditRow(conn, initialAudit);
                conn.commit();
                return record.withAuditTrail(List.of(initialAudit));
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    throw new DuplicateIdempotencyKeyException(
                            "Duplicate (tenant_id, idempotency_key) constraint violation");
                }
                throw ex;
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (DuplicateIdempotencyKeyException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to persist ReBAC decision record", ex);
        }
    }

    private RebacDecisionRecord updateWithOptimisticLockJdbc(
            RebacDecisionRecord updated,
            long expectedVersion,
            RebacAuditTransition auditTransition) {
        String updateSql =
                "UPDATE rj_stirling_pdf_reliability_incidents_f09 "
                        + "SET state = ?, version = ?, audit_checksum = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection()) {
            ensureSchemaInitialized(conn);
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, updated.state());
                    ps.setLong(2, updated.version());
                    ps.setString(3, updated.auditChecksum());
                    ps.setTimestamp(4, Timestamp.from(updated.updatedAt()));
                    ps.setString(5, updated.id());
                    ps.setString(6, updated.tenantId());
                    ps.setLong(7, expectedVersion);
                    rows = ps.executeUpdate();
                }
                if (rows == 0) {
                    conn.rollback();
                    throw new OptimisticLockConflictException(
                            "Optimistic lock conflict for record "
                                    + updated.id()
                                    + " at expectedVersion "
                                    + expectedVersion);
                }
                insertAuditRow(conn, auditTransition);
                conn.commit();
                List<RebacAuditTransition> trail =
                        loadAuditTrail(conn, updated.id(), updated.tenantId());
                return updated.withAuditTrail(trail);
            } catch (OptimisticLockConflictException ex) {
                throw ex;
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (OptimisticLockConflictException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update ReBAC decision record", ex);
        }
    }

    private boolean deleteCascadeJdbc(String id, String tenantId) {
        String deleteAuditSql =
                "DELETE FROM rj_stirling_pdf_reliability_audit_f09 "
                        + "WHERE incident_id = ? AND tenant_id = ?";
        String deleteIncidentSql =
                "DELETE FROM rj_stirling_pdf_reliability_incidents_f09 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection()) {
            ensureSchemaInitialized(conn);
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(deleteAuditSql)) {
                    ps.setString(1, id);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }
                int deleted;
                try (PreparedStatement ps = conn.prepareStatement(deleteIncidentSql)) {
                    ps.setString(1, id);
                    ps.setString(2, tenantId);
                    deleted = ps.executeUpdate();
                }
                conn.commit();
                return deleted > 0;
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to cascade-delete ReBAC decision record", ex);
        }
    }

    private List<RebacAuditTransition> findAuditTrailJdbc(String incidentId, String tenantId) {
        try (Connection conn = dataSource.getConnection()) {
            ensureSchemaInitialized(conn);
            return loadAuditTrail(conn, incidentId, tenantId);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load ReBAC audit trail", ex);
        }
    }

    private void insertAuditRow(Connection conn, RebacAuditTransition audit) throws SQLException {
        String insertAudit =
                "INSERT INTO rj_stirling_pdf_reliability_audit_f09 ("
                        + "audit_id, incident_id, tenant_id, from_state, to_state, actor_id, "
                        + "event_type, reason, previous_checksum, entry_checksum, occurred_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertAudit)) {
            ps.setString(1, audit.auditId());
            ps.setString(2, audit.incidentId());
            ps.setString(3, audit.tenantId());
            ps.setString(4, audit.fromState());
            ps.setString(5, audit.toState());
            ps.setString(6, audit.actorId());
            ps.setString(7, audit.eventType());
            ps.setString(8, audit.reason());
            ps.setString(9, audit.previousChecksum());
            ps.setString(10, audit.entryChecksum());
            ps.setTimestamp(11, Timestamp.from(audit.occurredAt()));
            ps.executeUpdate();
        }
    }

    private List<RebacAuditTransition> loadAuditTrail(
            Connection conn, String incidentId, String tenantId) throws SQLException {
        String sql =
                "SELECT audit_id, incident_id, tenant_id, from_state, to_state, actor_id, "
                        + "event_type, reason, previous_checksum, entry_checksum, occurred_at "
                        + "FROM rj_stirling_pdf_reliability_audit_f09 "
                        + "WHERE incident_id = ? AND tenant_id = ? "
                        + "ORDER BY occurred_at ASC, audit_id ASC";
        List<RebacAuditTransition> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, incidentId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp occurred = rs.getTimestamp("occurred_at");
                    result.add(
                            new RebacAuditTransition(
                                    rs.getString("audit_id"),
                                    rs.getString("incident_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("from_state"),
                                    rs.getString("to_state"),
                                    rs.getString("actor_id"),
                                    rs.getString("event_type"),
                                    rs.getString("reason"),
                                    rs.getString("previous_checksum"),
                                    rs.getString("entry_checksum"),
                                    occurred == null ? Instant.EPOCH : occurred.toInstant()));
                }
            }
        }
        return List.copyOf(result);
    }

    private static RebacDecisionRecord mapRecord(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        return new RebacDecisionRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getString("object_type"),
                rs.getString("object_id"),
                rs.getString("relation"),
                rs.getString("subject_id"),
                rs.getBoolean("allowed"),
                rs.getString("zed_token"),
                rs.getInt("tokens_remaining"),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                created == null ? Instant.EPOCH : created.toInstant(),
                updated == null ? Instant.EPOCH : updated.toInstant(),
                List.of());
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String sqlState = ex.getSQLState();
        if (sqlState != null && sqlState.startsWith("23")) {
            return true;
        }
        String msg = ex.getMessage();
        return msg != null && msg.toLowerCase().contains("unique");
    }

    private static String compositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    public static final class OptimisticLockConflictException extends RuntimeException {
        public OptimisticLockConflictException(String message) {
            super(message);
        }
    }

    public static final class DuplicateIdempotencyKeyException extends RuntimeException {
        public DuplicateIdempotencyKeyException(String message) {
            super(message);
        }
    }
}
