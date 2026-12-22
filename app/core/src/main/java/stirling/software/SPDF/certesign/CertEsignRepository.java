package stirling.software.SPDF.certesign;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.certesign.CertEsignModels.CertEsignAuditTransition;
import stirling.software.SPDF.certesign.CertEsignModels.CertEsignRecord;

@Repository
public class CertEsignRepository {

    public static final class ConflictException extends RuntimeException {
        private final String code;

        public ConflictException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    private final DataSource dataSource;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, CertEsignRecord> fallbackById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> fallbackIdByTenantIdem =
            new ConcurrentHashMap<>();

    @Autowired
    public CertEsignRepository(ObjectProvider<DataSource> dataSourceProvider) {
        this(dataSourceProvider != null ? dataSourceProvider.getIfAvailable() : null);
    }

    public CertEsignRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public synchronized CertEsignRecord insertIdempotent(CertEsignRecord record) {
        Optional<CertEsignRecord> existing =
                findByTenantAndIdempotencyKey(record.tenantId(), record.idempotencyKey());
        if (existing.isPresent()) {
            CertEsignRecord prev = existing.get();
            if (!prev.payloadSha256().equals(record.payloadSha256())) {
                throw new ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
            return prev;
        }
        if (dataSource != null) {
            ensureSchema();
            insertJdbc(record);
        }
        fallbackById.put(record.id(), record);
        fallbackIdByTenantIdem.put(
                tenantIdemKey(record.tenantId(), record.idempotencyKey()), record.id());
        return record;
    }

    public Optional<CertEsignRecord> findByTenantAndId(String tenantId, String id) {
        if (dataSource != null) {
            ensureSchema();
            Optional<CertEsignRecord> jdbc = findByTenantAndIdJdbc(tenantId, id);
            if (jdbc.isPresent()) {
                return jdbc;
            }
        }
        CertEsignRecord rec = fallbackById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public Optional<CertEsignRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String id = fallbackIdByTenantIdem.get(tenantIdemKey(tenantId, idempotencyKey));
        if (id != null) {
            return findByTenantAndId(tenantId, id);
        }
        if (dataSource != null) {
            ensureSchema();
            return findByTenantAndIdemJdbc(tenantId, idempotencyKey);
        }
        return Optional.empty();
    }

    public List<CertEsignRecord> listByTenant(String tenantId) {
        List<CertEsignRecord> out = new ArrayList<>();
        for (CertEsignRecord rec : fallbackById.values()) {
            if (rec.tenantId().equals(tenantId)) {
                out.add(rec);
            }
        }
        return List.copyOf(out);
    }

    public synchronized Optional<CertEsignRecord> updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String newState,
            String newAuditChecksum,
            CertEsignAuditTransition newTransition,
            Instant updatedAt) {
        Optional<CertEsignRecord> currentOpt = findByTenantAndId(tenantId, id);
        if (currentOpt.isEmpty()) {
            return Optional.empty();
        }
        CertEsignRecord current = currentOpt.get();
        if (current.version() != expectedVersion) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Expected version "
                            + expectedVersion
                            + " does not match current version "
                            + current.version());
        }
        List<CertEsignAuditTransition> nextAudit = new ArrayList<>(current.auditTrail());
        nextAudit.add(newTransition);

        CertEsignRecord updated =
                new CertEsignRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.payloadSha256(),
                        newState,
                        current.version() + 1L,
                        current.documentSha256(),
                        current.signerCn(),
                        current.certFingerprintSha256(),
                        current.signatureHex(),
                        current.signatureAlgorithm(),
                        current.tags(),
                        newAuditChecksum,
                        current.degradedFallbackUsed(),
                        current.latencyMs(),
                        current.createdAt(),
                        updatedAt,
                        List.copyOf(nextAudit));

        if (dataSource != null) {
            ensureSchema();
            updateJdbc(updated, expectedVersion, newTransition);
        }
        fallbackById.put(updated.id(), updated);
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String tenantId, String id) {
        Optional<CertEsignRecord> currentOpt = findByTenantAndId(tenantId, id);
        if (currentOpt.isEmpty()) {
            return false;
        }
        if (dataSource != null) {
            ensureSchema();
            deleteJdbc(tenantId, id);
        }
        fallbackById.remove(id);
        fallbackIdByTenantIdem.remove(tenantIdemKey(tenantId, currentOpt.get().idempotencyKey()));
        return true;
    }

    private void ensureSchema() {
        if (schemaInitialized.compareAndSet(false, true)) {
            try (Connection conn = dataSource.getConnection();
                    Statement st = conn.createStatement()) {
                st.execute(
                        """
                        CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f06_state_f06 (
                            id VARCHAR(64) PRIMARY KEY,
                            tenant_id VARCHAR(128) NOT NULL,
                            idempotency_key VARCHAR(255) NOT NULL,
                            payload_sha256 VARCHAR(64) NOT NULL,
                            state VARCHAR(32) NOT NULL,
                            version BIGINT NOT NULL DEFAULT 1,
                            document_sha256 VARCHAR(64) NOT NULL,
                            signer_cn VARCHAR(255) NOT NULL,
                            cert_fingerprint_sha256 VARCHAR(64) NOT NULL,
                            signature_hex VARCHAR(512) NOT NULL,
                            signature_algorithm VARCHAR(64) NOT NULL,
                            rrf_score DOUBLE PRECISION NOT NULL DEFAULT 0.0,
                            audit_checksum VARCHAR(64) NOT NULL,
                            degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                            latency_ms BIGINT NOT NULL DEFAULT 0,
                            created_at TIMESTAMP NOT NULL,
                            updated_at TIMESTAMP NOT NULL,
                            CONSTRAINT uq_r43_f06_tenant_idem UNIQUE (tenant_id, idempotency_key)
                        )
                        """);
                st.execute(
                        """
                        CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f06_audit_f06 (
                            id VARCHAR(64) PRIMARY KEY,
                            record_id VARCHAR(64) NOT NULL,
                            tenant_id VARCHAR(128) NOT NULL,
                            seq_no INT NOT NULL,
                            transition_state VARCHAR(32) NOT NULL,
                            prev_checksum VARCHAR(64) NOT NULL,
                            entry_checksum VARCHAR(64) NOT NULL,
                            event_type VARCHAR(128) NOT NULL,
                            created_at TIMESTAMP NOT NULL
                        )
                        """);
            } catch (SQLException ex) {
                schemaInitialized.set(false);
                throw new IllegalStateException("Failed to initialize R43-F06 schema", ex);
            }
        }
    }

    private void insertJdbc(CertEsignRecord rec) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_core_f06_state_f06 (
                    id, tenant_id, idempotency_key, payload_sha256, state, version,
                    document_sha256, signer_cn, cert_fingerprint_sha256, signature_hex,
                    signature_algorithm, rrf_score, audit_checksum, degraded_fallback_used,
                    latency_ms, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String auditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f06_audit_f06 (
                    id, record_id, tenant_id, seq_no, transition_state, prev_checksum,
                    entry_checksum, event_type, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql);
                    PreparedStatement aps = conn.prepareStatement(auditSql)) {
                ps.setString(1, rec.id());
                ps.setString(2, rec.tenantId());
                ps.setString(3, rec.idempotencyKey());
                ps.setString(4, rec.payloadSha256());
                ps.setString(5, rec.state());
                ps.setLong(6, rec.version());
                ps.setString(7, rec.documentSha256());
                ps.setString(8, rec.signerCn());
                ps.setString(9, rec.certFingerprintSha256());
                ps.setString(10, rec.signatureHex());
                ps.setString(11, rec.signatureAlgorithm());
                ps.setDouble(12, 0.0);
                ps.setString(13, rec.auditChecksum());
                ps.setBoolean(14, rec.degradedFallbackUsed());
                ps.setLong(15, rec.latencyMs());
                ps.setTimestamp(16, Timestamp.from(rec.createdAt()));
                ps.setTimestamp(17, Timestamp.from(rec.updatedAt()));
                ps.executeUpdate();
                for (CertEsignAuditTransition t : rec.auditTrail()) {
                    bindAudit(aps, t);
                    aps.addBatch();
                }
                aps.executeBatch();
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert R43-F06 record", ex);
        }
    }

    private void updateJdbc(
            CertEsignRecord updated, long expectedVersion, CertEsignAuditTransition newTransition) {
        String sql =
                """
                UPDATE rj_stirling_pdf_core_f06_state_f06
                   SET state = ?, version = ?, audit_checksum = ?, updated_at = ?
                 WHERE id = ? AND tenant_id = ? AND version = ?
                """;
        String auditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f06_audit_f06 (
                    id, record_id, tenant_id, seq_no, transition_state, prev_checksum,
                    entry_checksum, event_type, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql);
                    PreparedStatement aps = conn.prepareStatement(auditSql)) {
                ps.setString(1, updated.state());
                ps.setLong(2, updated.version());
                ps.setString(3, updated.auditChecksum());
                ps.setTimestamp(4, Timestamp.from(updated.updatedAt()));
                ps.setString(5, updated.id());
                ps.setString(6, updated.tenantId());
                ps.setLong(7, expectedVersion);
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    throw new ConflictException(
                            "OPTIMISTIC_LOCK_CONFLICT",
                            "Concurrent update detected on R43-F06 record");
                }
                bindAudit(aps, newTransition);
                aps.executeUpdate();
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update R43-F06 record", ex);
        }
    }

    private void deleteJdbc(String tenantId, String id) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement dAudit =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f06_audit_f06"
                                            + " WHERE tenant_id = ? AND record_id = ?");
                    PreparedStatement dState =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f06_state_f06"
                                            + " WHERE tenant_id = ? AND id = ?")) {
                dAudit.setString(1, tenantId);
                dAudit.setString(2, id);
                dAudit.executeUpdate();
                dState.setString(1, tenantId);
                dState.setString(2, id);
                dState.executeUpdate();
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete R43-F06 record", ex);
        }
    }

    private Optional<CertEsignRecord> findByTenantAndIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f06_state_f06 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(conn, rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query R43-F06 record", ex);
        }
    }

    private Optional<CertEsignRecord> findByTenantAndIdemJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f06_state_f06"
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(conn, rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query R43-F06 record by idempotency", ex);
        }
    }

    private CertEsignRecord mapRow(Connection conn, ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        String tenantId = rs.getString("tenant_id");
        CertEsignRecord cached = fallbackById.get(id);
        Set<String> tags = cached != null ? cached.tags() : Set.of();
        return new CertEsignRecord(
                id,
                tenantId,
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getString("document_sha256"),
                rs.getString("signer_cn"),
                rs.getString("cert_fingerprint_sha256"),
                rs.getString("signature_hex"),
                rs.getString("signature_algorithm"),
                tags,
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                loadAudits(conn, tenantId, id));
    }

    private List<CertEsignAuditTransition> loadAudits(
            Connection conn, String tenantId, String recordId) throws SQLException {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f06_audit_f06"
                        + " WHERE tenant_id = ? AND record_id = ? ORDER BY seq_no ASC";
        List<CertEsignAuditTransition> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(
                            new CertEsignAuditTransition(
                                    rs.getString("id"),
                                    rs.getString("record_id"),
                                    rs.getString("tenant_id"),
                                    rs.getInt("seq_no"),
                                    rs.getString("transition_state"),
                                    rs.getString("prev_checksum"),
                                    rs.getString("entry_checksum"),
                                    rs.getString("event_type"),
                                    rs.getTimestamp("created_at").toInstant()));
                }
            }
        }
        return List.copyOf(list);
    }

    private static void bindAudit(PreparedStatement ps, CertEsignAuditTransition t)
            throws SQLException {
        ps.setString(1, t.id());
        ps.setString(2, t.recordId());
        ps.setString(3, t.tenantId());
        ps.setInt(4, t.seqNo());
        ps.setString(5, t.transitionState());
        ps.setString(6, t.prevChecksum());
        ps.setString(7, t.entryChecksum());
        ps.setString(8, t.eventType());
        ps.setTimestamp(9, Timestamp.from(t.createdAt()));
    }

    private static String tenantIdemKey(String tenantId, String idem) {
        return Objects.requireNonNull(tenantId) + "::" + Objects.requireNonNull(idem);
    }
}
