package stirling.software.SPDF.r71slideweb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r71slideweb.R71SlideWebModels.SlideWebImportRecord;
import stirling.software.SPDF.r71slideweb.R71SlideWebModels.UsageEntry;
import stirling.software.SPDF.r71slideweb.R71SlideWebModels.UsageSummaryResponse;

/** JDBC DataSource repository for R43-F71 R30/R05 Slide & Web-Asset PDF Importer. */
@Repository
public class R71SlideWebRepository {

    private static final String TABLE = "rj_stirling_pdf_slide_web_imports_f71";
    private static final String USAGE_TABLE = "rj_stirling_pdf_slide_web_usage_f71";

    private final DataSource dataSource;

    @Autowired
    public R71SlideWebRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public SlideWebImportRecord insert(SlideWebImportRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, job_name, source_type, source_uri,"
                        + " render_dpi, preserve_hyperlinks, import_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.jobName());
            ps.setString(5, record.sourceType());
            ps.setString(6, record.sourceUri());
            ps.setInt(7, record.renderDpi());
            ps.setBoolean(8, record.preserveHyperlinks());
            ps.setString(9, record.importHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert slide/web import job", ex);
        }
    }

    public Optional<SlideWebImportRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, job_name, source_type, source_uri,"
                        + " render_dpi, preserve_hyperlinks, import_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find slide/web import job", ex);
        }
    }

    public Optional<SlideWebImportRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, job_name, source_type, source_uri,"
                        + " render_dpi, preserve_hyperlinks, import_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to find slide/web import job by idempotency key", ex);
        }
    }

    public List<SlideWebImportRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, job_name, source_type, source_uri,"
                        + " render_dpi, preserve_hyperlinks, import_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ?"
                        + (hasStatus ? " AND status = ?" : "")
                        + " ORDER BY updated_at DESC LIMIT ? OFFSET ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter.trim().toUpperCase());
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            List<SlideWebImportRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list slide/web import jobs", ex);
        }
    }

    public Optional<SlideWebImportRecord> updateWithOptimisticLock(
            SlideWebImportRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET job_name = ?, source_uri = ?, render_dpi = ?,"
                        + " preserve_hyperlinks = ?, import_hmac = ?, status = ?, payload_sha256 = ?,"
                        + " version = ?, updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.jobName());
            ps.setString(2, updated.sourceUri());
            ps.setInt(3, updated.renderDpi());
            ps.setBoolean(4, updated.preserveHyperlinks());
            ps.setString(5, updated.importHmac());
            ps.setString(6, updated.status());
            ps.setString(7, updated.payloadSha256());
            ps.setLong(8, updated.version());
            ps.setTimestamp(9, Timestamp.from(updated.updatedAt()));
            ps.setString(10, updated.tenantId());
            ps.setString(11, updated.id());
            ps.setLong(12, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update slide/web import job", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete slide/web import job", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, job_id, operation, actor_id, idempotency_key,"
                        + " render_dpi, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.jobId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.renderDpi());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record slide/web import usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, job_id, operation, actor_id, idempotency_key, render_dpi,"
                        + " http_status, event_type, correlation_id, created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, Math.max(1, Math.min(recentLimit, 100)));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recent.add(
                                new UsageEntry(
                                        rs.getString("id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("job_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("render_dpi"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            return new UsageSummaryResponse(tenantId, total, byOp, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize slide/web import usage", ex);
        }
    }

    private static SlideWebImportRecord mapRecord(ResultSet rs) throws SQLException {
        return new SlideWebImportRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("job_name"),
                rs.getString("source_type"),
                rs.getString("source_uri"),
                rs.getInt("render_dpi"),
                rs.getBoolean("preserve_hyperlinks"),
                rs.getString("import_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
