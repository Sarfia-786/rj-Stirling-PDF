package stirling.software.SPDF.zeroknowledge;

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

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeAuditTransition;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeRecord;

@Repository
public class ZeroKnowledgeRepository {

    public static final class ConflictException extends RuntimeException {
        private final String errorCode;

        public ConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    private final DataSource dataSource;
    private final AtomicBoolean schemaReady = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, ZeroKnowledgeRecord> fallbackById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> fallbackByTenantIdem =
            new ConcurrentHashMap<>();

    @Autowired
    public ZeroKnowledgeRepository(ObjectProvider<DataSource> dataSourceProvider) {
        this.dataSource = dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
    }

    public ZeroKnowledgeRecord insertIdempotent(ZeroKnowledgeRecord candidate) {
        if (dataSource != null) {
            ensureSchema();
            return insertJdbc(candidate);
        }
        String idemKey = idemCompositeKey(candidate.tenantId(), candidate.idempotencyKey());
        synchronized (fallbackByTenantIdem) {
            String existingId = fallbackByTenantIdem.get(idemKey);
            if (existingId != null) {
                ZeroKnowledgeRecord existing = fallbackById.get(existingId);
                if (existing != null) {
                    if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                        throw new ConflictException(
                                "IDEMPOTENCY_CONFLICT",
                                "Idempotency-Key already used with a divergent payload");
                    }
                    return existing;
                }
            }
            fallbackById.put(candidate.id(), candidate);
            fallbackByTenantIdem.put(idemKey, candidate.id());
            return candidate;
        }
    }

    public Optional<ZeroKnowledgeRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            ensureSchema();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT * FROM rj_stirling_pdf_core_f07_state_f07 WHERE tenant_id = ? AND idempotency_key = ?")) {
                ps.setString(1, tenantId);
                ps.setString(2, idempotencyKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(mapRecord(c, rs));
                    }
                }
                return Optional.empty();
            } catch (SQLException ex) {
                throw new IllegalStateException("R43-F07 JDBC lookup failed", ex);
            }
        }
        String id = fallbackByTenantIdem.get(idemCompositeKey(tenantId, idempotencyKey));
        return id == null ? Optional.empty() : Optional.ofNullable(fallbackById.get(id));
    }

    public Optional<ZeroKnowledgeRecord> findByTenantAndId(String tenantId, String id) {
        if (dataSource != null) {
            ensureSchema();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT * FROM rj_stirling_pdf_core_f07_state_f07 WHERE tenant_id = ? AND id = ?")) {
                ps.setString(1, tenantId);
                ps.setString(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(mapRecord(c, rs));
                    }
                }
                return Optional.empty();
            } catch (SQLException ex) {
                throw new IllegalStateException("R43-F07 JDBC findById failed", ex);
            }
        }
        ZeroKnowledgeRecord rec = fallbackById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public List<ZeroKnowledgeRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            ensureSchema();
            List<ZeroKnowledgeRecord> out = new ArrayList<>();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT * FROM rj_stirling_pdf_core_f07_state_f07 WHERE tenant_id = ? ORDER BY created_at DESC")) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(mapRecord(c, rs));
                    }
                }
                return out;
            } catch (SQLException ex) {
                throw new IllegalStateException("R43-F07 JDBC list failed", ex);
            }
        }
        return fallbackById.values().stream().filter(r -> r.tenantId().equals(tenantId)).toList();
    }

    public Optional<ZeroKnowledgeRecord> updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String newState,
            String newAuditChecksum,
            ZeroKnowledgeAuditTransition transition,
            Instant updatedAt) {
        if (dataSource != null) {
            ensureSchema();
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                try {
                    try (PreparedStatement ps =
                            c.prepareStatement(
                                    "UPDATE rj_stirling_pdf_core_f07_state_f07 SET state = ?, version = version + 1, audit_checksum = ?, updated_at = ? WHERE id = ? AND tenant_id = ? AND version = ?")) {
                        ps.setString(1, newState);
                        ps.setString(2, newAuditChecksum);
                        ps.setTimestamp(3, Timestamp.from(updatedAt));
                        ps.setString(4, id);
                        ps.setString(5, tenantId);
                        ps.setLong(6, expectedVersion);
                        int updated = ps.executeUpdate();
                        if (updated == 0) {
                            c.rollback();
                            if (findByTenantAndId(tenantId, id).isEmpty()) {
                                return Optional.empty();
                            }
                            throw new ConflictException(
                                    "OPTIMISTIC_LOCK_CONFLICT",
                                    "Expected version " + expectedVersion + " did not match");
                        }
                    }
                    insertAuditRow(c, transition);
                    c.commit();
                    return findByTenantAndId(tenantId, id);
                } catch (SQLException ex) {
                    c.rollback();
                    throw ex;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("R43-F07 JDBC update failed", ex);
            }
        }
        synchronized (fallbackById) {
            ZeroKnowledgeRecord cur = fallbackById.get(id);
            if (cur == null || !cur.tenantId().equals(tenantId)) {
                return Optional.empty();
            }
            if (cur.version() != expectedVersion) {
                throw new ConflictException(
                        "OPTIMISTIC_LOCK_CONFLICT",
                        "Expected version " + expectedVersion + " but found " + cur.version());
            }
            List<ZeroKnowledgeAuditTransition> trail = new ArrayList<>(cur.auditTrail());
            trail.add(transition);
            ZeroKnowledgeRecord next =
                    new ZeroKnowledgeRecord(
                            cur.id(),
                            cur.tenantId(),
                            cur.idempotencyKey(),
                            cur.payloadSha256(),
                            newState,
                            cur.version() + 1,
                            cur.plaintextSha256(),
                            cur.ciphertextSha256(),
                            cur.ivHex(),
                            cur.cipherAlgorithm(),
                            cur.zeroizedBytes(),
                            cur.webhookTarget(),
                            cur.webhookStatus(),
                            cur.backoffMs(),
                            cur.circuitState(),
                            newAuditChecksum,
                            cur.degradedFallbackUsed(),
                            cur.latencyMs(),
                            cur.createdAt(),
                            updatedAt,
                            List.copyOf(trail));
            fallbackById.put(id, next);
            return Optional.of(next);
        }
    }

    public boolean deleteCascade(String tenantId, String id) {
        if (dataSource != null) {
            ensureSchema();
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                try {
                    try (PreparedStatement psAudit =
                            c.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f07_audit_f07 WHERE record_id = ? AND tenant_id = ?")) {
                        psAudit.setString(1, id);
                        psAudit.setString(2, tenantId);
                        psAudit.executeUpdate();
                    }
                    int rows;
                    try (PreparedStatement ps =
                            c.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f07_state_f07 WHERE id = ? AND tenant_id = ?")) {
                        ps.setString(1, id);
                        ps.setString(2, tenantId);
                        rows = ps.executeUpdate();
                    }
                    c.commit();
                    return rows > 0;
                } catch (SQLException ex) {
                    c.rollback();
                    throw ex;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("R43-F07 JDBC delete failed", ex);
            }
        }
        synchronized (fallbackByTenantIdem) {
            ZeroKnowledgeRecord cur = fallbackById.get(id);
            if (cur == null || !cur.tenantId().equals(tenantId)) {
                return false;
            }
            fallbackById.remove(id);
            fallbackByTenantIdem.remove(idemCompositeKey(tenantId, cur.idempotencyKey()));
            return true;
        }
    }

    private ZeroKnowledgeRecord insertJdbc(ZeroKnowledgeRecord rec) {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                Optional<ZeroKnowledgeRecord> existing =
                        findByTenantAndIdempotencyKey(rec.tenantId(), rec.idempotencyKey());
                if (existing.isPresent()) {
                    c.rollback();
                    if (!existing.get().payloadSha256().equals(rec.payloadSha256())) {
                        throw new ConflictException(
                                "IDEMPOTENCY_CONFLICT",
                                "Idempotency-Key already used with a divergent payload");
                    }
                    return existing.get();
                }
                try (PreparedStatement ps =
                        c.prepareStatement(
                                "INSERT INTO rj_stirling_pdf_core_f07_state_f07 ("
                                        + "id, tenant_id, idempotency_key, payload_sha256, state, version, "
                                        + "plaintext_sha256, ciphertext_sha256, iv_hex, cipher_algorithm, zeroized_bytes, "
                                        + "webhook_target, webhook_status, backoff_ms, circuit_state, "
                                        + "audit_checksum, degraded_fallback_used, latency_ms, created_at, updated_at"
                                        + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    ps.setString(1, rec.id());
                    ps.setString(2, rec.tenantId());
                    ps.setString(3, rec.idempotencyKey());
                    ps.setString(4, rec.payloadSha256());
                    ps.setString(5, rec.state());
                    ps.setLong(6, rec.version());
                    ps.setString(7, rec.plaintextSha256());
                    ps.setString(8, rec.ciphertextSha256());
                    ps.setString(9, rec.ivHex());
                    ps.setString(10, rec.cipherAlgorithm());
                    ps.setLong(11, rec.zeroizedBytes());
                    ps.setString(12, rec.webhookTarget());
                    ps.setString(13, rec.webhookStatus());
                    ps.setLong(14, rec.backoffMs());
                    ps.setString(15, rec.circuitState());
                    ps.setString(16, rec.auditChecksum());
                    ps.setBoolean(17, rec.degradedFallbackUsed());
                    ps.setLong(18, rec.latencyMs());
                    ps.setTimestamp(19, Timestamp.from(rec.createdAt()));
                    ps.setTimestamp(20, Timestamp.from(rec.updatedAt()));
                    ps.executeUpdate();
                }
                for (ZeroKnowledgeAuditTransition t : rec.auditTrail()) {
                    insertAuditRow(c, t);
                }
                c.commit();
                return rec;
            } catch (SQLException ex) {
                c.rollback();
                throw ex;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("R43-F07 JDBC insert failed", ex);
        }
    }

    private void insertAuditRow(Connection c, ZeroKnowledgeAuditTransition t) throws SQLException {
        try (PreparedStatement ps =
                c.prepareStatement(
                        "INSERT INTO rj_stirling_pdf_core_f07_audit_f07 ("
                                + "id, record_id, tenant_id, seq_no, transition_state, prev_checksum, entry_checksum, event_type, created_at"
                                + ") VALUES (?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, t.id());
            ps.setString(2, t.recordId());
            ps.setString(3, t.tenantId());
            ps.setInt(4, t.seqNo());
            ps.setString(5, t.transitionState());
            ps.setString(6, t.prevChecksum());
            ps.setString(7, t.entryChecksum());
            ps.setString(8, t.eventType());
            ps.setTimestamp(9, Timestamp.from(t.createdAt()));
            ps.executeUpdate();
        }
    }

    private ZeroKnowledgeRecord mapRecord(Connection c, ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        String tenantId = rs.getString("tenant_id");
        List<ZeroKnowledgeAuditTransition> trail = new ArrayList<>();
        try (PreparedStatement ps =
                c.prepareStatement(
                        "SELECT * FROM rj_stirling_pdf_core_f07_audit_f07 WHERE record_id = ? AND tenant_id = ? ORDER BY seq_no ASC")) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet ars = ps.executeQuery()) {
                while (ars.next()) {
                    trail.add(
                            new ZeroKnowledgeAuditTransition(
                                    ars.getString("id"),
                                    ars.getString("record_id"),
                                    ars.getString("tenant_id"),
                                    ars.getInt("seq_no"),
                                    ars.getString("transition_state"),
                                    ars.getString("prev_checksum"),
                                    ars.getString("entry_checksum"),
                                    ars.getString("event_type"),
                                    ars.getTimestamp("created_at").toInstant()));
                }
            }
        }
        return new ZeroKnowledgeRecord(
                id,
                tenantId,
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getString("plaintext_sha256"),
                rs.getString("ciphertext_sha256"),
                rs.getString("iv_hex"),
                rs.getString("cipher_algorithm"),
                rs.getLong("zeroized_bytes"),
                rs.getString("webhook_target"),
                rs.getString("webhook_status"),
                rs.getLong("backoff_ms"),
                rs.getString("circuit_state"),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                List.copyOf(trail));
    }

    private void ensureSchema() {
        if (schemaReady.compareAndSet(false, true)) {
            try (Connection c = dataSource.getConnection();
                    Statement st = c.createStatement()) {
                st.execute(
                        "CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f07_state_f07 ("
                                + "id VARCHAR(128) PRIMARY KEY, tenant_id VARCHAR(128) NOT NULL, "
                                + "idempotency_key VARCHAR(256) NOT NULL, payload_sha256 VARCHAR(64) NOT NULL, "
                                + "state VARCHAR(64) NOT NULL, version BIGINT NOT NULL DEFAULT 1, "
                                + "plaintext_sha256 VARCHAR(64) NOT NULL, ciphertext_sha256 VARCHAR(64) NOT NULL, "
                                + "iv_hex VARCHAR(32) NOT NULL, cipher_algorithm VARCHAR(64) NOT NULL, "
                                + "zeroized_bytes BIGINT NOT NULL, webhook_target VARCHAR(512) NOT NULL, "
                                + "webhook_status VARCHAR(64) NOT NULL, backoff_ms BIGINT NOT NULL, "
                                + "circuit_state VARCHAR(32) NOT NULL, audit_checksum VARCHAR(64) NOT NULL, "
                                + "degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE, latency_ms BIGINT NOT NULL DEFAULT 1, "
                                + "created_at TIMESTAMP WITH TIME ZONE NOT NULL, updated_at TIMESTAMP WITH TIME ZONE NOT NULL, "
                                + "CONSTRAINT uq_r43_f07_tenant_idem UNIQUE (tenant_id, idempotency_key))");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f07_audit_f07 ("
                                + "id VARCHAR(128) PRIMARY KEY, record_id VARCHAR(128) NOT NULL, "
                                + "tenant_id VARCHAR(128) NOT NULL, seq_no INT NOT NULL, "
                                + "transition_state VARCHAR(64) NOT NULL, prev_checksum VARCHAR(64) NOT NULL, "
                                + "entry_checksum VARCHAR(64) NOT NULL, event_type VARCHAR(128) NOT NULL, "
                                + "created_at TIMESTAMP WITH TIME ZONE NOT NULL)");
            } catch (SQLException ex) {
                schemaReady.set(false);
                throw new IllegalStateException("R43-F07 schema init failed", ex);
            }
        }
    }

    private static String idemCompositeKey(String tenantId, String idem) {
        return tenantId + "::" + idem;
    }
}
