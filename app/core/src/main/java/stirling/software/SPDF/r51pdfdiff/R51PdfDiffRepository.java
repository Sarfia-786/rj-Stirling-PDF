package stirling.software.SPDF.r51pdfdiff;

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

import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.PdfDiffRecord;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UsageEntry;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UsageSummaryResponse;

/** JDBC DataSource repository for R43-F51 Pixel + Structural PDF Diff Comparator. */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R51PdfDiffRepository {

    private static final String TABLE = "rj_stirling_pdf_diff_jobs_f51";
    private static final String USAGE_TABLE = "rj_stirling_pdf_diff_usage_f51";

    private final DataSource dataSource;

    @Autowired
    public R51PdfDiffRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_51__create_rj_stirling_pdf_diff_jobs_f51.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public PdfDiffRecord insert(PdfDiffRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, baseline_doc_sha256,"
                        + " candidate_doc_sha256, diff_mode, render_dpi, tolerance_pct,"
                        + " diff_report_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.baselineDocSha256());
            ps.setString(5, record.candidateDocSha256());
            ps.setString(6, record.diffMode());
            ps.setInt(7, record.renderDpi());
            ps.setInt(8, record.tolerancePct());
            ps.setString(9, record.diffReportHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert PDF diff job", ex);
        }
    }

    public Optional<PdfDiffRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, baseline_doc_sha256,"
                        + " candidate_doc_sha256, diff_mode, render_dpi, tolerance_pct,"
                        + " diff_report_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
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
            throw new IllegalStateException("Failed to find PDF diff job", ex);
        }
    }

    public Optional<PdfDiffRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, baseline_doc_sha256,"
                        + " candidate_doc_sha256, diff_mode, render_dpi, tolerance_pct,"
                        + " diff_report_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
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
            throw new IllegalStateException("Failed to find PDF diff job by idempotency key", ex);
        }
    }

    public List<PdfDiffRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, baseline_doc_sha256,"
                        + " candidate_doc_sha256, diff_mode, render_dpi, tolerance_pct,"
                        + " diff_report_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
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
            List<PdfDiffRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list PDF diff jobs", ex);
        }
    }

    public Optional<PdfDiffRecord> updateWithOptimisticLock(
            PdfDiffRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET diff_mode = ?, render_dpi = ?, tolerance_pct = ?,"
                        + " diff_report_hmac = ?, status = ?, payload_sha256 = ?, version = ?,"
                        + " updated_at = ? WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.diffMode());
            ps.setInt(2, updated.renderDpi());
            ps.setInt(3, updated.tolerancePct());
            ps.setString(4, updated.diffReportHmac());
            ps.setString(5, updated.status());
            ps.setString(6, updated.payloadSha256());
            ps.setLong(7, updated.version());
            ps.setTimestamp(8, Timestamp.from(updated.updatedAt()));
            ps.setString(9, updated.tenantId());
            ps.setString(10, updated.id());
            ps.setLong(11, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update PDF diff job", ex);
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
            throw new IllegalStateException("Failed to delete PDF diff job", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, diff_job_id, operation, actor_id, idempotency_key,"
                        + " render_dpi, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.diffJobId());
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
            throw new IllegalStateException("Failed to record PDF diff usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt, AVG(render_dpi) AS avg_dpi FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, diff_job_id, operation, actor_id, idempotency_key,"
                        + " render_dpi, http_status, event_type, correlation_id, created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long weightedDpi = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        double avg = rs.getDouble("avg_dpi");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
                        weightedDpi += Math.round(avg * c);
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
                                        rs.getString("diff_job_id"),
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
            long avgDpi = total == 0 ? 0L : Math.round((double) weightedDpi / total);
            return new UsageSummaryResponse(tenantId, total, byOp, avgDpi, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize PDF diff usage", ex);
        }
    }

    private static PdfDiffRecord mapRecord(ResultSet rs) throws SQLException {
        return new PdfDiffRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("baseline_doc_sha256"),
                rs.getString("candidate_doc_sha256"),
                rs.getString("diff_mode"),
                rs.getInt("render_dpi"),
                rs.getInt("tolerance_pct"),
                rs.getString("diff_report_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
