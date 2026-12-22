package stirling.software.SPDF.pdfa3;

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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ComplianceFinding;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ConflictException;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationAuditEntry;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for PDF/A-3 validation state and audit trail with automatic DDL
 * initialization and a thread-safe in-memory fallback when no {@link DataSource} bean is active.
 */
@Repository
public class PdfA3ValidatorRepository {

    private static final TypeReference<List<ComplianceFinding>> FINDINGS_LIST_TYPE =
            new TypeReference<>() {};

    private static final String DDL_STATE_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f04_state_f04 (
                id VARCHAR(64) PRIMARY KEY,
                tenant_id VARCHAR(128) NOT NULL,
                idempotency_key VARCHAR(128) NOT NULL,
                payload_sha256 VARCHAR(64) NOT NULL,
                state VARCHAR(32) NOT NULL,
                version BIGINT NOT NULL,
                conformance_level VARCHAR(32) NOT NULL,
                compliant BOOLEAN NOT NULL,
                confidence_score DOUBLE PRECISION NOT NULL,
                findings_json TEXT NOT NULL,
                audit_checksum VARCHAR(64) NOT NULL,
                degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                latency_ms BIGINT NOT NULL,
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                CONSTRAINT uq_rj_f04_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
            )
            """;

    private static final String DDL_AUDIT_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f04_audit_f04 (
                audit_id VARCHAR(64) PRIMARY KEY,
                validation_id VARCHAR(64) NOT NULL,
                tenant_id VARCHAR(128) NOT NULL,
                sequence_num BIGINT NOT NULL,
                event_type VARCHAR(128) NOT NULL,
                actor_id VARCHAR(128) NOT NULL,
                previous_checksum VARCHAR(64) NOT NULL,
                entry_checksum VARCHAR(64) NOT NULL,
                details_json TEXT NOT NULL,
                created_at TIMESTAMP NOT NULL,
                CONSTRAINT fk_rj_f04_audit_state
                    FOREIGN KEY (validation_id)
                    REFERENCES rj_stirling_pdf_core_f04_state_f04 (id)
                    ON DELETE CASCADE,
                CONSTRAINT uq_rj_f04_audit_seq UNIQUE (validation_id, sequence_num)
            )
            """;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);

    private final Object memoryLock = new Object();
    private final ConcurrentHashMap<String, ValidationRecord> recordsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantAndKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<ValidationAuditEntry>> auditsByValidationId =
            new ConcurrentHashMap<>();

    @Autowired
    public PdfA3ValidatorRepository(
            ObjectProvider<DataSource> dataSourceProvider, ObjectMapper objectMapper) {
        this.dataSourceProvider = dataSourceProvider;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public PdfA3ValidatorRepository(ObjectMapper objectMapper) {
        this(null, objectMapper);
    }

    public Optional<String> findOwnerTenant(String id) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            ValidationRecord rec = recordsById.get(id);
            return rec == null ? Optional.empty() : Optional.of(rec.tenantId());
        }
        ensureSchema(ds);
        String sql = "SELECT tenant_id FROM rj_stirling_pdf_core_f04_state_f04 WHERE id = ?";
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.ofNullable(rs.getString("tenant_id"));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to look up validation owner", ex);
        }
    }

    public Optional<ValidationRecord> findByIdAndTenant(String id, String tenantId) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            ValidationRecord rec = recordsById.get(id);
            if (rec == null || !rec.tenantId().equals(tenantId)) {
                return Optional.empty();
            }
            return Optional.of(rec);
        }
        ensureSchema(ds);
        String sql =
                """
                SELECT id, tenant_id, idempotency_key, payload_sha256, state, version,
                       conformance_level, compliant, confidence_score, findings_json,
                       audit_checksum, degraded_fallback_used, latency_ms, created_at, updated_at
                FROM rj_stirling_pdf_core_f04_state_f04
                WHERE id = ? AND tenant_id = ?
                """;
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRecord(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load validation record", ex);
        }
    }

    public Optional<ValidationRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            String id = idByTenantAndKey.get(compositeKey(tenantId, idempotencyKey));
            if (id == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(recordsById.get(id));
        }
        ensureSchema(ds);
        String sql =
                """
                SELECT id, tenant_id, idempotency_key, payload_sha256, state, version,
                       conformance_level, compliant, confidence_score, findings_json,
                       audit_checksum, degraded_fallback_used, latency_ms, created_at, updated_at
                FROM rj_stirling_pdf_core_f04_state_f04
                WHERE tenant_id = ? AND idempotency_key = ?
                """;
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRecord(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to look up idempotency key", ex);
        }
    }

    public ValidationRecord insertWithAudit(
            ValidationRecord record, ValidationAuditEntry auditEntry) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (memoryLock) {
                String compKey = compositeKey(record.tenantId(), record.idempotencyKey());
                if (idByTenantAndKey.containsKey(compKey)) {
                    throw new ConflictException(
                            "IDEMPOTENCY_CONFLICT",
                            "Duplicate (tenant_id, idempotency_key) constraint violation");
                }
                recordsById.put(record.id(), record);
                idByTenantAndKey.put(compKey, record.id());
                List<ValidationAuditEntry> list = new ArrayList<>();
                list.add(auditEntry);
                auditsByValidationId.put(record.id(), list);
                return record;
            }
        }
        ensureSchema(ds);
        String insertStateSql =
                """
                INSERT INTO rj_stirling_pdf_core_f04_state_f04 (
                    id, tenant_id, idempotency_key, payload_sha256, state, version,
                    conformance_level, compliant, confidence_score, findings_json,
                    audit_checksum, degraded_fallback_used, latency_ms, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String insertAuditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f04_audit_f04 (
                    audit_id, validation_id, tenant_id, sequence_num, event_type,
                    actor_id, previous_checksum, entry_checksum, details_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = ds.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement psState = conn.prepareStatement(insertStateSql);
                    PreparedStatement psAudit = conn.prepareStatement(insertAuditSql)) {
                psState.setString(1, record.id());
                psState.setString(2, record.tenantId());
                psState.setString(3, record.idempotencyKey());
                psState.setString(4, record.payloadSha256());
                psState.setString(5, record.state());
                psState.setLong(6, record.version());
                psState.setString(7, record.conformanceLevel());
                psState.setBoolean(8, record.compliant());
                psState.setDouble(9, record.confidenceScore());
                psState.setString(10, serializeFindings(record.findings()));
                psState.setString(11, record.auditChecksum());
                psState.setBoolean(12, record.degradedFallbackUsed());
                psState.setLong(13, record.latencyMs());
                psState.setTimestamp(14, Timestamp.from(record.createdAt()));
                psState.setTimestamp(15, Timestamp.from(record.updatedAt()));
                psState.executeUpdate();

                bindAuditParams(psAudit, auditEntry);
                psAudit.executeUpdate();

                conn.commit();
                return record;
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    throw new ConflictException(
                            "IDEMPOTENCY_CONFLICT",
                            "Duplicate (tenant_id, idempotency_key) constraint violation");
                }
                throw new IllegalStateException("Failed to insert validation record", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database transaction failed during insert", ex);
        }
    }

    public Optional<ValidationRecord> updateStateOptimistic(
            String id,
            String tenantId,
            long expectedVersion,
            String newState,
            String newAuditChecksum,
            Instant updatedAt,
            ValidationAuditEntry auditEntry) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (memoryLock) {
                ValidationRecord existing = recordsById.get(id);
                if (existing == null || !existing.tenantId().equals(tenantId)) {
                    return Optional.empty();
                }
                if (existing.version() != expectedVersion) {
                    return Optional.empty();
                }
                ValidationRecord updated =
                        new ValidationRecord(
                                existing.id(),
                                existing.tenantId(),
                                existing.idempotencyKey(),
                                existing.payloadSha256(),
                                newState,
                                existing.version() + 1L,
                                existing.conformanceLevel(),
                                existing.compliant(),
                                existing.confidenceScore(),
                                existing.findings(),
                                newAuditChecksum,
                                existing.degradedFallbackUsed(),
                                existing.latencyMs(),
                                existing.createdAt(),
                                updatedAt,
                                existing.webhookSignature(),
                                existing.eventType());
                recordsById.put(id, updated);
                auditsByValidationId
                        .computeIfAbsent(id, unused -> new ArrayList<>())
                        .add(auditEntry);
                return Optional.of(updated);
            }
        }
        ensureSchema(ds);
        String updateSql =
                """
                UPDATE rj_stirling_pdf_core_f04_state_f04
                SET state = ?, version = version + 1, audit_checksum = ?, updated_at = ?
                WHERE id = ? AND tenant_id = ? AND version = ?
                """;
        String insertAuditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f04_audit_f04 (
                    audit_id, validation_id, tenant_id, sequence_num, event_type,
                    actor_id, previous_checksum, entry_checksum, details_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = ds.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement psUpdate = conn.prepareStatement(updateSql);
                    PreparedStatement psAudit = conn.prepareStatement(insertAuditSql)) {
                psUpdate.setString(1, newState);
                psUpdate.setString(2, newAuditChecksum);
                psUpdate.setTimestamp(3, Timestamp.from(updatedAt));
                psUpdate.setString(4, id);
                psUpdate.setString(5, tenantId);
                psUpdate.setLong(6, expectedVersion);
                int rows = psUpdate.executeUpdate();
                if (rows == 0) {
                    conn.rollback();
                    return Optional.empty();
                }

                bindAuditParams(psAudit, auditEntry);
                psAudit.executeUpdate();

                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to update validation record", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
            return findByIdAndTenant(id, tenantId);
        } catch (SQLException ex) {
            throw new IllegalStateException("Database transaction failed during update", ex);
        }
    }

    public boolean deleteCascade(String id, String tenantId) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (memoryLock) {
                ValidationRecord existing = recordsById.get(id);
                if (existing == null || !existing.tenantId().equals(tenantId)) {
                    return false;
                }
                recordsById.remove(id);
                idByTenantAndKey.remove(compositeKey(tenantId, existing.idempotencyKey()));
                auditsByValidationId.remove(id);
                return true;
            }
        }
        ensureSchema(ds);
        String deleteAuditSql =
                "DELETE FROM rj_stirling_pdf_core_f04_audit_f04 WHERE validation_id = ? AND tenant_id = ?";
        String deleteStateSql =
                "DELETE FROM rj_stirling_pdf_core_f04_state_f04 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = ds.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement psAudit = conn.prepareStatement(deleteAuditSql);
                    PreparedStatement psState = conn.prepareStatement(deleteStateSql)) {
                psAudit.setString(1, id);
                psAudit.setString(2, tenantId);
                psAudit.executeUpdate();

                psState.setString(1, id);
                psState.setString(2, tenantId);
                int deleted = psState.executeUpdate();
                conn.commit();
                return deleted > 0;
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to delete validation record", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database transaction failed during delete", ex);
        }
    }

    public List<ValidationAuditEntry> findAuditEntries(String validationId, String tenantId) {
        DataSource ds = resolveDataSource();
        if (ds == null) {
            synchronized (memoryLock) {
                List<ValidationAuditEntry> list = auditsByValidationId.get(validationId);
                if (list == null) {
                    return List.of();
                }
                return list.stream()
                        .filter(e -> e.tenantId().equals(tenantId))
                        .sorted(Comparator.comparingLong(ValidationAuditEntry::sequenceNum))
                        .toList();
            }
        }
        ensureSchema(ds);
        String sql =
                """
                SELECT audit_id, validation_id, tenant_id, sequence_num, event_type,
                       actor_id, previous_checksum, entry_checksum, details_json, created_at
                FROM rj_stirling_pdf_core_f04_audit_f04
                WHERE validation_id = ? AND tenant_id = ?
                ORDER BY sequence_num ASC
                """;
        List<ValidationAuditEntry> entries = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, validationId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(
                            new ValidationAuditEntry(
                                    rs.getString("audit_id"),
                                    rs.getString("validation_id"),
                                    rs.getString("tenant_id"),
                                    rs.getLong("sequence_num"),
                                    rs.getString("event_type"),
                                    rs.getString("actor_id"),
                                    rs.getString("previous_checksum"),
                                    rs.getString("entry_checksum"),
                                    rs.getString("details_json"),
                                    rs.getTimestamp("created_at").toInstant()));
                }
            }
            return List.copyOf(entries);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load validation audit entries", ex);
        }
    }

    private DataSource resolveDataSource() {
        return dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
    }

    private void ensureSchema(DataSource ds) {
        if (schemaInitialized.get()) {
            return;
        }
        synchronized (schemaInitialized) {
            if (schemaInitialized.get()) {
                return;
            }
            try (Connection conn = ds.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute(DDL_STATE_TABLE);
                stmt.execute(DDL_AUDIT_TABLE);
                schemaInitialized.set(true);
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to initialize PDF/A-3 schema", ex);
            }
        }
    }

    private ValidationRecord mapRecord(ResultSet rs) throws SQLException {
        return new ValidationRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getString("conformance_level"),
                rs.getBoolean("compliant"),
                rs.getDouble("confidence_score"),
                deserializeFindings(rs.getString("findings_json")),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                null,
                PdfA3ValidatorService.EVENT_TYPE);
    }

    private static void bindAuditParams(PreparedStatement ps, ValidationAuditEntry entry)
            throws SQLException {
        ps.setString(1, entry.auditId());
        ps.setString(2, entry.validationId());
        ps.setString(3, entry.tenantId());
        ps.setLong(4, entry.sequenceNum());
        ps.setString(5, entry.eventType());
        ps.setString(6, entry.actorId());
        ps.setString(7, entry.previousChecksum());
        ps.setString(8, entry.entryChecksum());
        ps.setString(9, entry.detailsJson());
        ps.setTimestamp(10, Timestamp.from(entry.createdAt()));
    }

    private String serializeFindings(List<ComplianceFinding> findings) {
        try {
            return objectMapper.writeValueAsString(findings == null ? List.of() : findings);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize compliance findings", ex);
        }
    }

    private List<ComplianceFinding> deserializeFindings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, FINDINGS_LIST_TYPE);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize compliance findings", ex);
        }
    }

    private static String compositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String sqlState = ex.getSQLState();
        return sqlState != null && sqlState.startsWith("23");
    }
}
