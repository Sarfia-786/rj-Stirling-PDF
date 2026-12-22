package stirling.software.SPDF.r62wcagtag;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTagException;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTreeRecord;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTreeUsageRecord;

/** Real JDBC repository backed strictly by an injected DataSource with no in-memory fallback. */
@Repository
public class R62WcagTagRepository {

    private static final String TREE_COLUMNS =
            "id, tenant_id, idempotency_key, profile_name, wcag_level, document_lang, "
                    + "node_count, require_alt_text, audit_hmac, status, payload_sha256, "
                    + "version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, tree_id, operation, actor_id, idempotency_key, "
                    + "node_count, http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R62WcagTagRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public WcagTreeRecord insert(WcagTreeRecord record) {
        String sql =
                "INSERT INTO rj_stirling_pdf_wcag_trees_f62 ("
                        + TREE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.profileName());
            ps.setString(5, record.wcagLevel());
            ps.setString(6, record.documentLang());
            ps.setInt(7, record.nodeCount());
            ps.setBoolean(8, record.requireAltText());
            ps.setString(9, record.auditHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setInt(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert WCAG tag tree", ex);
        }
    }

    public Optional<WcagTreeRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + TREE_COLUMNS
                        + " FROM rj_stirling_pdf_wcag_trees_f62 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTreeRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query WCAG tag tree by id", ex);
        }
    }

    public Optional<WcagTreeRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + TREE_COLUMNS
                        + " FROM rj_stirling_pdf_wcag_trees_f62 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTreeRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query WCAG tag tree by idempotency key", ex);
        }
    }

    public List<WcagTreeRecord> listByTenant(String tenantId, String statusFilter, int limit) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT "
                        + TREE_COLUMNS
                        + " FROM rj_stirling_pdf_wcag_trees_f62 WHERE tenant_id = ?"
                        + (hasStatus ? " AND status = ?" : "")
                        + " ORDER BY created_at DESC FETCH FIRST ? ROWS ONLY";
        List<WcagTreeRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx, Math.max(1, Math.min(limit, 500)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapTreeRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list WCAG tag trees", ex);
        }
    }

    public boolean updateWithVersion(WcagTreeRecord updated, int expectedVersion) {
        String sql =
                "UPDATE rj_stirling_pdf_wcag_trees_f62 "
                        + "SET profile_name = ?, wcag_level = ?, document_lang = ?, "
                        + "node_count = ?, require_alt_text = ?, audit_hmac = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.profileName());
            ps.setString(2, updated.wcagLevel());
            ps.setString(3, updated.documentLang());
            ps.setInt(4, updated.nodeCount());
            ps.setBoolean(5, updated.requireAltText());
            ps.setString(6, updated.auditHmac());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setInt(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setInt(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update WCAG tag tree", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM rj_stirling_pdf_wcag_trees_f62 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete WCAG tag tree", ex);
        }
    }

    public WcagTreeUsageRecord insertUsage(WcagTreeUsageRecord usage) {
        String sql =
                "INSERT INTO rj_stirling_pdf_wcag_tree_usage_f62 ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.treeId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            ps.setString(6, usage.idempotencyKey());
            ps.setInt(7, usage.nodeCount());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert WCAG tag tree usage event", ex);
        }
    }

    public List<WcagTreeUsageRecord> listUsageByTree(String tenantId, String treeId, int limit) {
        String sql =
                "SELECT "
                        + USAGE_COLUMNS
                        + " FROM rj_stirling_pdf_wcag_tree_usage_f62 "
                        + "WHERE tenant_id = ? AND tree_id = ? "
                        + "ORDER BY created_at DESC FETCH FIRST ? ROWS ONLY";
        List<WcagTreeUsageRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, treeId);
            ps.setInt(3, Math.max(1, Math.min(limit, 500)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsageRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list WCAG tag tree usage events", ex);
        }
    }

    private static WcagTreeRecord mapTreeRow(ResultSet rs) throws SQLException {
        return new WcagTreeRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("profile_name"),
                rs.getString("wcag_level"),
                rs.getString("document_lang"),
                rs.getInt("node_count"),
                rs.getBoolean("require_alt_text"),
                rs.getString("audit_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static WcagTreeUsageRecord mapUsageRow(ResultSet rs) throws SQLException {
        return new WcagTreeUsageRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("tree_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("node_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static WcagTagException translateSqlException(String message, SQLException ex) {
        String state = ex.getSQLState();
        if (state != null && state.startsWith("23")) {
            return new WcagTagException(409, "CONFLICT", message + ": constraint violation", false);
        }
        return new WcagTagException(500, "DB_ERROR", message, true);
    }
}
