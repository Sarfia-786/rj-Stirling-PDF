package stirling.software.SPDF.highthroughput;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.highthroughput.HighThroughputModels.AuditTransition;
import stirling.software.SPDF.highthroughput.HighThroughputModels.SidecarJobRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Repository
public class HighThroughputRepository {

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
    private final ObjectMapper objectMapper;
    private boolean schemaInitialized;
    private final ConcurrentHashMap<String, SidecarJobRecord> fallbackById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> fallbackIdByTenantIdem =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, byte[]> artifactBytesByTenantRecord =
            new ConcurrentHashMap<>();

    @Autowired
    public HighThroughputRepository(
            ObjectProvider<DataSource> dataSourceProvider, ObjectMapper objectMapper) {
        this(dataSourceProvider != null ? dataSourceProvider.getIfAvailable() : null, objectMapper);
    }

    public HighThroughputRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public synchronized SidecarJobRecord insertIdempotent(
            SidecarJobRecord record, byte[] outputBytes) {
        Optional<SidecarJobRecord> existing =
                findByTenantAndIdempotencyKey(record.tenantId(), record.idempotencyKey());
        if (existing.isPresent()) {
            SidecarJobRecord prev = existing.get();
            if (!prev.payloadSha256().equals(record.payloadSha256())) {
                throw new ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
            return prev;
        }

        if (dataSource != null) {
            ensureSchema();
            insertJdbc(record, outputBytes);
        } else {
            fallbackById.put(record.id(), record);
            fallbackIdByTenantIdem.put(
                    tenantIdemKey(record.tenantId(), record.idempotencyKey()), record.id());
            if (outputBytes != null) {
                artifactBytesByTenantRecord.put(
                        tenantRecordKey(record.tenantId(), record.id()), outputBytes.clone());
            }
        }
        return record;
    }

    public Optional<SidecarJobRecord> findByTenantAndId(String tenantId, String id) {
        if (dataSource != null) {
            ensureSchema();
            return findByTenantAndIdJdbc(tenantId, id);
        }
        SidecarJobRecord rec = fallbackById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public Optional<SidecarJobRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            ensureSchema();
            return findByTenantAndIdemJdbc(tenantId, idempotencyKey);
        }
        String id = fallbackIdByTenantIdem.get(tenantIdemKey(tenantId, idempotencyKey));
        if (id == null) {
            return Optional.empty();
        }
        return findByTenantAndId(tenantId, id);
    }

    public Optional<byte[]> findArtifactBytes(String tenantId, String recordId) {
        if (dataSource != null) {
            ensureSchema();
            return findArtifactBytesJdbc(tenantId, recordId);
        }
        byte[] bytes = artifactBytesByTenantRecord.get(tenantRecordKey(tenantId, recordId));
        return bytes == null ? Optional.empty() : Optional.of(bytes.clone());
    }

    public synchronized Optional<SidecarJobRecord> updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String newState,
            String newAuditChecksum,
            AuditTransition newTransition,
            Instant updatedAt) {
        Optional<SidecarJobRecord> currentOpt = findByTenantAndId(tenantId, id);
        if (currentOpt.isEmpty()) {
            return Optional.empty();
        }
        SidecarJobRecord current = currentOpt.get();
        if (current.version() != expectedVersion) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Expected version "
                            + expectedVersion
                            + " does not match current version "
                            + current.version());
        }

        long nextVersion = current.version() + 1L;
        List<AuditTransition> nextAudit = new ArrayList<>(current.auditTrail());
        nextAudit.add(newTransition);

        SidecarJobRecord updated =
                new SidecarJobRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.payloadSha256(),
                        current.operationId(),
                        newState,
                        nextVersion,
                        current.executionOrder(),
                        current.resultSummary(),
                        current.outputSha256(),
                        current.outputHmac(),
                        newAuditChecksum,
                        current.degradedFallbackUsed(),
                        current.latencyMs(),
                        current.createdAt(),
                        updatedAt,
                        List.copyOf(nextAudit));

        if (dataSource != null) {
            ensureSchema();
            updateJdbc(updated, expectedVersion, newTransition);
        } else {
            fallbackById.put(updated.id(), updated);
        }
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String tenantId, String id) {
        Optional<SidecarJobRecord> currentOpt = findByTenantAndId(tenantId, id);
        if (currentOpt.isEmpty()) {
            return false;
        }
        SidecarJobRecord current = currentOpt.get();
        if (dataSource != null) {
            ensureSchema();
            deleteJdbc(tenantId, id);
        } else {
            fallbackById.remove(id);
            fallbackIdByTenantIdem.remove(tenantIdemKey(tenantId, current.idempotencyKey()));
        }
        artifactBytesByTenantRecord.remove(tenantRecordKey(tenantId, id));
        return true;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try (Connection conn = dataSource.getConnection();
                Statement st = conn.createStatement()) {
            try {
                st.execute(
                        """
                        SELECT job.id, audit.id, artifact.record_id
                          FROM rj_stirling_pdf_core_f01_state_f01 job
                          CROSS JOIN rj_stirling_pdf_core_f01_audit_f01 audit
                          CROSS JOIN rj_stirling_pdf_core_f01_artifact_f01 artifact
                         WHERE 1 = 0
                        """);
                schemaInitialized = true;
                return;
            } catch (SQLException missingTable) {
                // Preserve bootstrap for unmigrated local databases, not for permission errors.
                String state = missingTable.getSQLState();
                if (!"42P01".equals(state) && !"42S02".equals(state) && !"42S04".equals(state)) {
                    throw missingTable;
                }
            }
            st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f01_state_f01 (
                        id VARCHAR(64) PRIMARY KEY,
                        tenant_id VARCHAR(128) NOT NULL,
                        idempotency_key VARCHAR(255) NOT NULL,
                        payload_sha256 VARCHAR(64) NOT NULL,
                        operation_id VARCHAR(128) NOT NULL,
                        state VARCHAR(32) NOT NULL,
                        version BIGINT NOT NULL DEFAULT 1,
                        steps_json TEXT NOT NULL,
                        result_summary_json TEXT NOT NULL,
                        output_sha256 VARCHAR(64) NOT NULL,
                        output_hmac VARCHAR(64) NOT NULL,
                        audit_checksum VARCHAR(64) NOT NULL,
                        degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                        latency_ms BIGINT NOT NULL DEFAULT 0,
                        created_at TIMESTAMP NOT NULL,
                        updated_at TIMESTAMP NOT NULL,
                        CONSTRAINT uq_r43_f01_tenant_idem UNIQUE (tenant_id, idempotency_key)
                    )
                    """);
            st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f01_audit_f01 (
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
            st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f01_artifact_f01 (
                        record_id VARCHAR(64) PRIMARY KEY,
                        pdf_bytes BYTEA NOT NULL,
                        CONSTRAINT fk_r43_f01_artifact_record
                            FOREIGN KEY (record_id)
                            REFERENCES rj_stirling_pdf_core_f01_state_f01 (id)
                            ON DELETE CASCADE
                    )
                    """);
            schemaInitialized = true;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to initialize R43-F01 schema", ex);
        }
    }

    private Optional<byte[]> findArtifactBytesJdbc(String tenantId, String recordId) {
        String sql =
                """
                SELECT artifact.pdf_bytes
                  FROM rj_stirling_pdf_core_f01_artifact_f01 artifact
                  JOIN rj_stirling_pdf_core_f01_state_f01 job ON job.id = artifact.record_id
                 WHERE job.tenant_id = ? AND job.id = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getBytes(1)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to read R43-F01 artifact", ex);
        }
    }

    private void insertJdbc(SidecarJobRecord record, byte[] outputBytes) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_core_f01_state_f01 (
                    id, tenant_id, idempotency_key, payload_sha256, operation_id, state, version,
                    steps_json, result_summary_json, output_sha256, output_hmac, audit_checksum,
                    degraded_fallback_used, latency_ms, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String auditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f01_audit_f01 (
                    id, record_id, tenant_id, seq_no, transition_state, prev_checksum,
                    entry_checksum, event_type, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql);
                    PreparedStatement aps = conn.prepareStatement(auditSql)) {
                ps.setString(1, record.id());
                ps.setString(2, record.tenantId());
                ps.setString(3, record.idempotencyKey());
                ps.setString(4, record.payloadSha256());
                ps.setString(5, record.operationId());
                ps.setString(6, record.state());
                ps.setLong(7, record.version());
                ps.setString(8, writeJson(record.executionOrder()));
                ps.setString(9, writeJson(record.resultSummary()));
                ps.setString(10, record.outputSha256());
                ps.setString(11, record.outputHmac());
                ps.setString(12, record.auditChecksum());
                ps.setBoolean(13, record.degradedFallbackUsed());
                ps.setLong(14, record.latencyMs());
                ps.setTimestamp(15, Timestamp.from(record.createdAt()));
                ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
                ps.executeUpdate();

                for (AuditTransition t : record.auditTrail()) {
                    bindAudit(aps, t);
                    aps.addBatch();
                }
                aps.executeBatch();
                if (outputBytes != null) {
                    try (PreparedStatement artifact =
                            conn.prepareStatement(
                                    "INSERT INTO rj_stirling_pdf_core_f01_artifact_f01"
                                            + " (record_id, pdf_bytes) VALUES (?, ?)")) {
                        artifact.setString(1, record.id());
                        artifact.setBytes(2, outputBytes);
                        artifact.executeUpdate();
                    }
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to persist R43-F01 record", ex);
        }
    }

    private void updateJdbc(
            SidecarJobRecord updated, long expectedVersion, AuditTransition newTransition) {
        String sql =
                """
                UPDATE rj_stirling_pdf_core_f01_state_f01
                   SET state = ?, version = ?, audit_checksum = ?, updated_at = ?
                 WHERE id = ? AND tenant_id = ? AND version = ?
                """;
        String auditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f01_audit_f01 (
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
                int rows = ps.executeUpdate();
                if (rows == 0) {
                    conn.rollback();
                    throw new ConflictException(
                            "OPTIMISTIC_LOCK_CONFLICT",
                            "Concurrent update detected on R43-F01 record");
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
            throw new IllegalStateException("Failed to update R43-F01 record", ex);
        }
    }

    private void deleteJdbc(String tenantId, String id) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement dAudit =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f01_audit_f01"
                                            + " WHERE tenant_id = ? AND record_id = ?");
                    PreparedStatement dState =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f01_state_f01"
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
            throw new IllegalStateException("Failed to delete R43-F01 record", ex);
        }
    }

    private Optional<SidecarJobRecord> findByTenantAndIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f01_state_f01 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(conn, rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query R43-F01 record by id", ex);
        }
    }

    private Optional<SidecarJobRecord> findByTenantAndIdemJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f01_state_f01"
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(conn, rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query R43-F01 record by idempotency", ex);
        }
    }

    private SidecarJobRecord mapRow(Connection conn, ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        String tenantId = rs.getString("tenant_id");
        List<AuditTransition> audits = loadAudits(conn, tenantId, id);
        return new SidecarJobRecord(
                id,
                tenantId,
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("operation_id"),
                rs.getString("state"),
                rs.getLong("version"),
                readStringList(rs.getString("steps_json")),
                readMap(rs.getString("result_summary_json")),
                rs.getString("output_sha256"),
                rs.getString("output_hmac"),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                audits);
    }

    private List<AuditTransition> loadAudits(Connection conn, String tenantId, String recordId)
            throws SQLException {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f01_audit_f01"
                        + " WHERE tenant_id = ? AND record_id = ? ORDER BY seq_no ASC";
        List<AuditTransition> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(
                            new AuditTransition(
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

    private static void bindAudit(PreparedStatement ps, AuditTransition t) throws SQLException {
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

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON column", ex);
        }
    }

    private List<String> readStringList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private Map<String, Object> readMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (JacksonException ex) {
            return Map.of();
        }
    }

    private static String tenantIdemKey(String tenantId, String idem) {
        return tenantId + "::" + idem;
    }

    private static String tenantRecordKey(String tenantId, String recordId) {
        return tenantId + "::" + recordId;
    }
}
