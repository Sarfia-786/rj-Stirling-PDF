package stirling.software.SPDF.r54preflight;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightApiException;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightRecord;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightUsageRecord;

/**
 * JDBC repository for R43-F54 print preflight records and usage audit events. Uses real DataSource
 * connections with parameterized SQL and zero in-memory fallback.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R54PreflightRepository {

    private static final String PREFLIGHT_COLUMNS =
            "id, tenant_id, idempotency_key, job_name, imposition_mode, bleed_mm, color_space, "
                    + "min_image_dpi, preflight_hmac, status, payload_sha256, version, "
                    + "created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, preflight_id, operation, actor_id, idempotency_key, min_image_dpi, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R54PreflightRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_54__create_rj_stirling_pdf_print_preflights_f54.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public Optional<PreflightRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + PREFLIGHT_COLUMNS
                        + " FROM rj_stirling_pdf_print_preflights_f54 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapPreflight(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_READ_ERROR", "Failed to load preflight record", true);
        }
    }

    public Optional<PreflightRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + PREFLIGHT_COLUMNS
                        + " FROM rj_stirling_pdf_print_preflights_f54 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapPreflight(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_READ_ERROR", "Failed to query preflight idempotency key", true);
        }
    }

    public List<PreflightRecord> listByTenant(String tenantId, String statusFilter, int limit) {
        boolean filterByStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                filterByStatus
                        ? "SELECT "
                                + PREFLIGHT_COLUMNS
                                + " FROM rj_stirling_pdf_print_preflights_f54 "
                                + "WHERE tenant_id = ? AND status = ? "
                                + "ORDER BY updated_at DESC, id ASC LIMIT ?"
                        : "SELECT "
                                + PREFLIGHT_COLUMNS
                                + " FROM rj_stirling_pdf_print_preflights_f54 "
                                + "WHERE tenant_id = ? "
                                + "ORDER BY updated_at DESC, id ASC LIMIT ?";
        List<PreflightRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (filterByStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapPreflight(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_READ_ERROR", "Failed to list preflight records", true);
        }
    }

    public PreflightRecord insert(PreflightRecord record, PreflightUsageRecord usage) {
        String insertPreflightSql =
                "INSERT INTO rj_stirling_pdf_print_preflights_f54 ("
                        + PREFLIGHT_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(insertPreflightSql)) {
                    ps.setString(1, record.id());
                    ps.setString(2, record.tenantId());
                    ps.setString(3, record.idempotencyKey());
                    ps.setString(4, record.jobName());
                    ps.setString(5, record.impositionMode());
                    ps.setInt(6, record.bleedMm());
                    ps.setString(7, record.colorSpace());
                    ps.setInt(8, record.minImageDpi());
                    ps.setString(9, record.preflightHmac());
                    ps.setString(10, record.status());
                    ps.setString(11, record.payloadSha256());
                    ps.setLong(12, record.version());
                    ps.setString(13, record.createdBy());
                    ps.setTimestamp(14, Timestamp.from(record.createdAt()));
                    ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
                    ps.executeUpdate();
                }
                if (usage != null) {
                    insertUsage(conn, usage);
                }
                conn.commit();
                return record;
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    throw new PreflightApiException(
                            409,
                            "DUPLICATE_IDEMPOTENCY_KEY",
                            "A preflight job with this idempotency key already exists",
                            false);
                }
                throw new PreflightApiException(
                        500, "DB_WRITE_ERROR", "Failed to insert preflight record", true);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_CONNECTION_ERROR", "Failed to obtain database connection", true);
        }
    }

    public boolean updateWithOptimisticLock(
            PreflightRecord updated, long expectedVersion, PreflightUsageRecord usage) {
        String updateSql =
                "UPDATE rj_stirling_pdf_print_preflights_f54 "
                        + "SET job_name = ?, imposition_mode = ?, bleed_mm = ?, color_space = ?, "
                        + "min_image_dpi = ?, preflight_hmac = ?, status = ?, payload_sha256 = ?, "
                        + "version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, updated.jobName());
                    ps.setString(2, updated.impositionMode());
                    ps.setInt(3, updated.bleedMm());
                    ps.setString(4, updated.colorSpace());
                    ps.setInt(5, updated.minImageDpi());
                    ps.setString(6, updated.preflightHmac());
                    ps.setString(7, updated.status());
                    ps.setString(8, updated.payloadSha256());
                    ps.setLong(9, updated.version());
                    ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
                    ps.setString(11, updated.tenantId());
                    ps.setString(12, updated.id());
                    ps.setLong(13, expectedVersion);
                    rows = ps.executeUpdate();
                }
                if (rows == 1 && usage != null) {
                    insertUsage(conn, usage);
                }
                conn.commit();
                return rows == 1;
            } catch (SQLException ex) {
                conn.rollback();
                throw new PreflightApiException(
                        500, "DB_WRITE_ERROR", "Failed to update preflight record", true);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_CONNECTION_ERROR", "Failed to obtain database connection", true);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_print_preflights_f54 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_WRITE_ERROR", "Failed to delete preflight record", true);
        }
    }

    public void recordUsage(PreflightUsageRecord usage) {
        try (Connection conn = dataSource.getConnection()) {
            insertUsage(conn, usage);
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_WRITE_ERROR", "Failed to record preflight usage event", true);
        }
    }

    public List<PreflightUsageRecord> listUsageByPreflight(
            String tenantId, String preflightId, int limit) {
        String sql =
                "SELECT "
                        + USAGE_COLUMNS
                        + " FROM rj_stirling_pdf_print_preflight_usage_f54 "
                        + "WHERE tenant_id = ? AND preflight_id = ? "
                        + "ORDER BY created_at DESC, id ASC LIMIT ?";
        List<PreflightUsageRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, preflightId);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsage(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new PreflightApiException(
                    500, "DB_READ_ERROR", "Failed to list preflight usage events", true);
        }
    }

    private void insertUsage(Connection conn, PreflightUsageRecord usage) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_print_preflight_usage_f54 ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.preflightId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.minImageDpi());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
        }
    }

    private static PreflightRecord mapPreflight(ResultSet rs) throws SQLException {
        return new PreflightRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("job_name"),
                rs.getString("imposition_mode"),
                rs.getInt("bleed_mm"),
                rs.getString("color_space"),
                rs.getInt("min_image_dpi"),
                rs.getString("preflight_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static PreflightUsageRecord mapUsage(ResultSet rs) throws SQLException {
        return new PreflightUsageRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("preflight_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("min_image_dpi"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String sqlState = ex.getSQLState();
        return "23505".equals(sqlState) || "23000".equals(sqlState);
    }
}
