package stirling.software.SPDF.r34ocr;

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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrAuditTransition;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactionRecord;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.PiiRedactionFinding;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Repository
public class R34OcrRedactionRepository {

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
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, OcrRedactionRecord> fallbackById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> fallbackIdByTenantIdem =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, byte[]> scrubbedPdfByTenantRecord =
            new ConcurrentHashMap<>();

    @Autowired
    public R34OcrRedactionRepository(
            ObjectProvider<DataSource> dataSourceProvider, ObjectMapper objectMapper) {
        this(dataSourceProvider != null ? dataSourceProvider.getIfAvailable() : null, objectMapper);
    }

    public R34OcrRedactionRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public synchronized OcrRedactionRecord insertIdempotent(
            OcrRedactionRecord record, byte[] scrubbedPdfBytes) {
        Optional<OcrRedactionRecord> existing =
                findByTenantAndIdempotencyKey(record.tenantId(), record.idempotencyKey());
        if (existing.isPresent()) {
            OcrRedactionRecord prev = existing.get();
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
        } else {
            fallbackById.put(record.id(), record);
            fallbackIdByTenantIdem.put(
                    tenantIdemKey(record.tenantId(), record.idempotencyKey()), record.id());
        }
        if (scrubbedPdfBytes != null) {
            scrubbedPdfByTenantRecord.put(
                    tenantRecordKey(record.tenantId(), record.id()), scrubbedPdfBytes.clone());
        }
        return record;
    }

    public Optional<OcrRedactionRecord> findByTenantAndId(String tenantId, String id) {
        if (dataSource != null) {
            ensureSchema();
            return findByTenantAndIdJdbc(tenantId, id);
        }
        OcrRedactionRecord rec = fallbackById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public Optional<OcrRedactionRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            ensureSchema();
            return findByTenantAndIdemJdbc(tenantId, idempotencyKey);
        }
        String id = fallbackIdByTenantIdem.get(tenantIdemKey(tenantId, idempotencyKey));
        return id == null ? Optional.empty() : findByTenantAndId(tenantId, id);
    }

    public Optional<byte[]> findScrubbedPdf(String tenantId, String id) {
        byte[] bytes = scrubbedPdfByTenantRecord.get(tenantRecordKey(tenantId, id));
        return bytes == null ? Optional.empty() : Optional.of(bytes.clone());
    }

    public synchronized Optional<OcrRedactionRecord> updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String newState,
            String newAuditChecksum,
            OcrAuditTransition newTransition,
            Instant updatedAt) {
        Optional<OcrRedactionRecord> currentOpt = findByTenantAndId(tenantId, id);
        if (currentOpt.isEmpty()) {
            return Optional.empty();
        }
        OcrRedactionRecord current = currentOpt.get();
        if (current.version() != expectedVersion) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Expected version "
                            + expectedVersion
                            + " does not match current version "
                            + current.version());
        }
        List<OcrAuditTransition> nextAudit = new ArrayList<>(current.auditTrail());
        nextAudit.add(newTransition);

        OcrRedactionRecord updated =
                new OcrRedactionRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.payloadSha256(),
                        newState,
                        current.version() + 1L,
                        current.pagesProcessed(),
                        current.piiEntitiesRedacted(),
                        current.redactedTextPreview(),
                        current.redactedTextSha256(),
                        current.outputHmac(),
                        newAuditChecksum,
                        current.cacheHit(),
                        current.degradedFallbackUsed(),
                        current.latencyMs(),
                        current.findings(),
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
        Optional<OcrRedactionRecord> currentOpt = findByTenantAndId(tenantId, id);
        if (currentOpt.isEmpty()) {
            return false;
        }
        if (dataSource != null) {
            ensureSchema();
            deleteJdbc(tenantId, id);
        } else {
            fallbackById.remove(id);
            fallbackIdByTenantIdem.remove(
                    tenantIdemKey(tenantId, currentOpt.get().idempotencyKey()));
        }
        scrubbedPdfByTenantRecord.remove(tenantRecordKey(tenantId, id));
        return true;
    }

    private void ensureSchema() {
        if (schemaInitialized.compareAndSet(false, true)) {
            try (Connection conn = dataSource.getConnection();
                    Statement st = conn.createStatement()) {
                st.execute(
                        """
                        CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f02_state_f02 (
                            id VARCHAR(64) PRIMARY KEY,
                            tenant_id VARCHAR(128) NOT NULL,
                            idempotency_key VARCHAR(255) NOT NULL,
                            payload_sha256 VARCHAR(64) NOT NULL,
                            state VARCHAR(32) NOT NULL,
                            version BIGINT NOT NULL DEFAULT 1,
                            pages_processed INT NOT NULL DEFAULT 0,
                            pii_entities_redacted INT NOT NULL DEFAULT 0,
                            redacted_text_sha256 VARCHAR(64) NOT NULL,
                            output_hmac VARCHAR(64) NOT NULL,
                            audit_checksum VARCHAR(64) NOT NULL,
                            cache_hit BOOLEAN NOT NULL DEFAULT FALSE,
                            degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                            latency_ms BIGINT NOT NULL DEFAULT 0,
                            findings_json TEXT NOT NULL,
                            created_at TIMESTAMP NOT NULL,
                            updated_at TIMESTAMP NOT NULL,
                            CONSTRAINT uq_r43_f02_tenant_idem UNIQUE (tenant_id, idempotency_key)
                        )
                        """);
                st.execute(
                        """
                        CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f02_audit_f02 (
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
                throw new IllegalStateException("Failed to initialize R43-F02 schema", ex);
            }
        }
    }

    private void insertJdbc(OcrRedactionRecord rec) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_core_f02_state_f02 (
                    id, tenant_id, idempotency_key, payload_sha256, state, version,
                    pages_processed, pii_entities_redacted, redacted_text_sha256, output_hmac,
                    audit_checksum, cache_hit, degraded_fallback_used, latency_ms, findings_json,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String auditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f02_audit_f02 (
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
                ps.setInt(7, rec.pagesProcessed());
                ps.setInt(8, rec.piiEntitiesRedacted());
                ps.setString(9, rec.redactedTextSha256());
                ps.setString(10, rec.outputHmac());
                ps.setString(11, rec.auditChecksum());
                ps.setBoolean(12, rec.cacheHit());
                ps.setBoolean(13, rec.degradedFallbackUsed());
                ps.setLong(14, rec.latencyMs());
                ps.setString(15, writeJson(rec.findings()));
                ps.setTimestamp(16, Timestamp.from(rec.createdAt()));
                ps.setTimestamp(17, Timestamp.from(rec.updatedAt()));
                ps.executeUpdate();
                for (OcrAuditTransition t : rec.auditTrail()) {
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
            throw new IllegalStateException("Failed to insert R43-F02 record", ex);
        }
    }

    private void updateJdbc(
            OcrRedactionRecord updated, long expectedVersion, OcrAuditTransition newTransition) {
        String sql =
                """
                UPDATE rj_stirling_pdf_core_f02_state_f02
                   SET state = ?, version = ?, audit_checksum = ?, updated_at = ?
                 WHERE id = ? AND tenant_id = ? AND version = ?
                """;
        String auditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f02_audit_f02 (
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
                            "Concurrent update detected on R43-F02 record");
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
            throw new IllegalStateException("Failed to update R43-F02 record", ex);
        }
    }

    private void deleteJdbc(String tenantId, String id) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement dAudit =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f02_audit_f02"
                                            + " WHERE tenant_id = ? AND record_id = ?");
                    PreparedStatement dState =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_core_f02_state_f02"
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
            throw new IllegalStateException("Failed to delete R43-F02 record", ex);
        }
    }

    private Optional<OcrRedactionRecord> findByTenantAndIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f02_state_f02 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(conn, rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query R43-F02 record", ex);
        }
    }

    private Optional<OcrRedactionRecord> findByTenantAndIdemJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f02_state_f02"
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(conn, rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query R43-F02 record by idempotency", ex);
        }
    }

    private OcrRedactionRecord mapRow(Connection conn, ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        String tenantId = rs.getString("tenant_id");
        return new OcrRedactionRecord(
                id,
                tenantId,
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getInt("pages_processed"),
                rs.getInt("pii_entities_redacted"),
                "",
                rs.getString("redacted_text_sha256"),
                rs.getString("output_hmac"),
                rs.getString("audit_checksum"),
                rs.getBoolean("cache_hit"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                readFindings(rs.getString("findings_json")),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                loadAudits(conn, tenantId, id));
    }

    private List<OcrAuditTransition> loadAudits(Connection conn, String tenantId, String recordId)
            throws SQLException {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f02_audit_f02"
                        + " WHERE tenant_id = ? AND record_id = ? ORDER BY seq_no ASC";
        List<OcrAuditTransition> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(
                            new OcrAuditTransition(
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

    private static void bindAudit(PreparedStatement ps, OcrAuditTransition t) throws SQLException {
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
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private List<PiiRedactionFinding> readFindings(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<List<PiiRedactionFinding>>() {});
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private static String tenantIdemKey(String tenantId, String idem) {
        return tenantId + "::" + idem;
    }

    private static String tenantRecordKey(String tenantId, String id) {
        return tenantId + "::" + id;
    }
}
