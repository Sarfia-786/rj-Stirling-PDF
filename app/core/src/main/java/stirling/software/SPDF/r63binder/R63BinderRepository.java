package stirling.software.SPDF.r63binder;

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

import stirling.software.SPDF.r63binder.R63BinderModels.BinderMode;
import stirling.software.SPDF.r63binder.R63BinderModels.BinderStatus;
import stirling.software.SPDF.r63binder.R63BinderModels.ClosingBinderRecord;
import stirling.software.SPDF.r63binder.R63BinderModels.R63BinderException;
import stirling.software.SPDF.r63binder.R63BinderModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F63 closing binders and immutable usage ledger. Uses a real
 * injected DataSource with strict tenant scoping and no in-memory fallback.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R63BinderRepository {

    private static final String TABLE_BINDERS = "rj_stirling_pdf_closing_binders_f63";
    private static final String TABLE_USAGE = "rj_stirling_pdf_closing_binder_usage_f63";

    private static final String BINDER_COLUMNS =
            "id, tenant_id, idempotency_key, binder_title, binder_mode, document_count, "
                    + "include_bates_index, include_cover_tabs, manifest_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, binder_id, operation, actor_id, idempotency_key, document_count, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R63BinderRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_63__create_rj_stirling_pdf_closing_binders_f63.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public ClosingBinderRecord insertBinder(ClosingBinderRecord binder) {
        String sql =
                "INSERT INTO "
                        + TABLE_BINDERS
                        + " ("
                        + BINDER_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, binder.id());
            ps.setString(2, binder.tenantId());
            ps.setString(3, binder.idempotencyKey());
            ps.setString(4, binder.binderTitle());
            ps.setString(5, binder.binderMode().name());
            ps.setInt(6, binder.documentCount());
            ps.setBoolean(7, binder.includeBatesIndex());
            ps.setBoolean(8, binder.includeCoverTabs());
            ps.setString(9, binder.manifestHmac());
            ps.setString(10, binder.status().name());
            ps.setString(11, binder.payloadSha256());
            ps.setInt(12, binder.version());
            ps.setString(13, binder.createdBy());
            ps.setTimestamp(14, Timestamp.from(binder.createdAt()));
            ps.setTimestamp(15, Timestamp.from(binder.updatedAt()));
            ps.executeUpdate();
            return binder;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert closing binder", ex);
        }
    }

    public Optional<ClosingBinderRecord> findBinderById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + BINDER_COLUMNS
                        + " FROM "
                        + TABLE_BINDERS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapBinder(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to read closing binder", ex);
        }
    }

    public Optional<ClosingBinderRecord> findBinderByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + BINDER_COLUMNS
                        + " FROM "
                        + TABLE_BINDERS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapBinder(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query closing binder by idempotency key", ex);
        }
    }

    public List<ClosingBinderRecord> listBinders(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + BINDER_COLUMNS
                        + " FROM "
                        + TABLE_BINDERS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<ClosingBinderRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapBinder(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list closing binders", ex);
        }
    }

    public boolean updateBinderOptimistic(ClosingBinderRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_BINDERS
                        + " SET binder_title = ?, binder_mode = ?, document_count = ?, "
                        + "include_bates_index = ?, include_cover_tabs = ?, manifest_hmac = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.binderTitle());
            ps.setString(2, updated.binderMode().name());
            ps.setInt(3, updated.documentCount());
            ps.setBoolean(4, updated.includeBatesIndex());
            ps.setBoolean(5, updated.includeCoverTabs());
            ps.setString(6, updated.manifestHmac());
            ps.setString(7, updated.status().name());
            ps.setString(8, updated.payloadSha256());
            ps.setInt(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.id());
            ps.setString(12, updated.tenantId());
            ps.setInt(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update closing binder", ex);
        }
    }

    public boolean deleteBinder(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_BINDERS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete closing binder", ex);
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
            ps.setString(3, usage.binderId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.documentCount());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to append closing binder usage ledger record", ex);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String binderIdFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        boolean filterByBinder = binderIdFilter != null && !binderIdFilter.isBlank();
        String sql =
                filterByBinder
                        ? "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? AND binder_id = ? "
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
            if (filterByBinder) {
                ps.setString(2, binderIdFilter.trim());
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
            throw translateSqlException("Failed to list closing binder usage ledger records", ex);
        }
    }

    private static ClosingBinderRecord mapBinder(ResultSet rs) throws SQLException {
        return new ClosingBinderRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("binder_title"),
                BinderMode.valueOf(rs.getString("binder_mode")),
                rs.getInt("document_count"),
                rs.getBoolean("include_bates_index"),
                rs.getBoolean("include_cover_tabs"),
                rs.getString("manifest_hmac"),
                BinderStatus.valueOf(rs.getString("status")),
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
                rs.getString("binder_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("document_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R63BinderException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R63BinderException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R63BinderException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
