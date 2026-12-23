package stirling.software.SPDF.r55acroform;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r55acroform.R55AcroFormModels.AcroFormTemplateRecord;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.FlattenMode;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.FormStatus;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.R55AcroFormException;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F55 AcroForm templates and immutable usage ledger. Uses a real
 * injected DataSource with strict tenant scoping and no in-memory fallback.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R55AcroFormRepository {

    private static final String TABLE_TEMPLATES = "rj_stirling_pdf_acroform_templates_f55";
    private static final String TABLE_USAGE = "rj_stirling_pdf_acroform_usage_f55";

    private static final String TEMPLATE_COLUMNS =
            "id, tenant_id, idempotency_key, form_name, field_count, flatten_mode, "
                    + "enable_calculation_js, schema_sha256, form_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, form_id, operation, actor_id, idempotency_key, field_count, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R55AcroFormRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_55__create_rj_stirling_pdf_acroform_templates_f55.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public AcroFormTemplateRecord insertTemplate(AcroFormTemplateRecord template) {
        String sql =
                "INSERT INTO "
                        + TABLE_TEMPLATES
                        + " ("
                        + TEMPLATE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, template.id());
            ps.setString(2, template.tenantId());
            ps.setString(3, template.idempotencyKey());
            ps.setString(4, template.formName());
            ps.setInt(5, template.fieldCount());
            ps.setString(6, template.flattenMode().name());
            ps.setBoolean(7, template.enableCalculationJs());
            ps.setString(8, template.schemaSha256());
            ps.setString(9, template.formHmac());
            ps.setString(10, template.status().name());
            ps.setString(11, template.payloadSha256());
            ps.setInt(12, template.version());
            ps.setString(13, template.createdBy());
            ps.setTimestamp(14, Timestamp.from(template.createdAt()));
            ps.setTimestamp(15, Timestamp.from(template.updatedAt()));
            ps.executeUpdate();
            return template;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert AcroForm template", ex);
        }
    }

    public Optional<AcroFormTemplateRecord> findTemplateById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + TEMPLATE_COLUMNS
                        + " FROM "
                        + TABLE_TEMPLATES
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTemplate(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to read AcroForm template", ex);
        }
    }

    public Optional<AcroFormTemplateRecord> findTemplateByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + TEMPLATE_COLUMNS
                        + " FROM "
                        + TABLE_TEMPLATES
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTemplate(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query AcroForm template by idempotency key", ex);
        }
    }

    public List<AcroFormTemplateRecord> listTemplates(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + TEMPLATE_COLUMNS
                        + " FROM "
                        + TABLE_TEMPLATES
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<AcroFormTemplateRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapTemplate(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list AcroForm templates", ex);
        }
    }

    public boolean updateTemplateOptimistic(AcroFormTemplateRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_TEMPLATES
                        + " SET form_name = ?, field_count = ?, flatten_mode = ?, "
                        + "enable_calculation_js = ?, schema_sha256 = ?, form_hmac = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.formName());
            ps.setInt(2, updated.fieldCount());
            ps.setString(3, updated.flattenMode().name());
            ps.setBoolean(4, updated.enableCalculationJs());
            ps.setString(5, updated.schemaSha256());
            ps.setString(6, updated.formHmac());
            ps.setString(7, updated.status().name());
            ps.setString(8, updated.payloadSha256());
            ps.setInt(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.id());
            ps.setString(12, updated.tenantId());
            ps.setInt(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update AcroForm template", ex);
        }
    }

    public boolean deleteTemplate(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_TEMPLATES + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete AcroForm template", ex);
        }
    }

    public UsageLedgerRecord insertUsage(UsageLedgerRecord usage) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.formId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.fieldCount());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to append usage ledger record", ex);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String formIdFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        boolean filterByForm = formIdFilter != null && !formIdFilter.isBlank();
        String sql =
                filterByForm
                        ? "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? AND form_id = ? "
                                + "ORDER BY created_at DESC, id ASC LIMIT ?"
                        : "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? "
                                + "ORDER BY created_at DESC, id ASC LIMIT ?";
        List<UsageLedgerRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            if (filterByForm) {
                ps.setString(2, formIdFilter.trim());
                ps.setInt(3, safeLimit);
            } else {
                ps.setInt(2, safeLimit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsage(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list usage ledger records", ex);
        }
    }

    private static AcroFormTemplateRecord mapTemplate(ResultSet rs) throws SQLException {
        return new AcroFormTemplateRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("form_name"),
                rs.getInt("field_count"),
                FlattenMode.valueOf(rs.getString("flatten_mode")),
                rs.getBoolean("enable_calculation_js"),
                rs.getString("schema_sha256"),
                rs.getString("form_hmac"),
                FormStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static UsageLedgerRecord mapUsage(ResultSet rs) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new UsageLedgerRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("form_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("field_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R55AcroFormException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R55AcroFormException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R55AcroFormException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
