package stirling.software.SPDF.r50compress;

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

import stirling.software.SPDF.r50compress.R50CompressModels.CodecProfile;
import stirling.software.SPDF.r50compress.R50CompressModels.CompressionJobRecord;
import stirling.software.SPDF.r50compress.R50CompressModels.JobStatus;
import stirling.software.SPDF.r50compress.R50CompressModels.R50CompressException;
import stirling.software.SPDF.r50compress.R50CompressModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F50 deep compression jobs and immutable usage ledger. Uses a real
 * injected DataSource with strict tenant scoping and no in-memory fallback.
 */
@Repository
public class R50CompressRepository {

    private static final String TABLE_JOBS = "rj_stirling_pdf_deep_compression_jobs_f50";
    private static final String TABLE_USAGE = "rj_stirling_pdf_deep_compression_usage_f50";

    private static final String JOB_COLUMNS =
            "id, tenant_id, idempotency_key, document_name, codec_profile, target_dpi, "
                    + "quality_pct, preserve_text_layer, source_bytes, compression_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, job_id, operation, actor_id, idempotency_key, source_bytes, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R50CompressRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public CompressionJobRecord insertJob(CompressionJobRecord job) {
        String sql =
                "INSERT INTO "
                        + TABLE_JOBS
                        + " ("
                        + JOB_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, job.id());
            ps.setString(2, job.tenantId());
            ps.setString(3, job.idempotencyKey());
            ps.setString(4, job.documentName());
            ps.setString(5, job.codecProfile().name());
            ps.setInt(6, job.targetDpi());
            ps.setInt(7, job.qualityPct());
            ps.setBoolean(8, job.preserveTextLayer());
            ps.setLong(9, job.sourceBytes());
            ps.setString(10, job.compressionHmac());
            ps.setString(11, job.status().name());
            ps.setString(12, job.payloadSha256());
            ps.setInt(13, job.version());
            ps.setString(14, job.createdBy());
            ps.setTimestamp(15, Timestamp.from(job.createdAt()));
            ps.setTimestamp(16, Timestamp.from(job.updatedAt()));
            ps.executeUpdate();
            return job;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert compression job", ex);
        }
    }

    public Optional<CompressionJobRecord> findJobById(String tenantId, String id) {
        String sql =
                "SELECT " + JOB_COLUMNS + " FROM " + TABLE_JOBS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapJob(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to read compression job", ex);
        }
    }

    public Optional<CompressionJobRecord> findJobByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + JOB_COLUMNS
                        + " FROM "
                        + TABLE_JOBS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapJob(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query compression job by idempotency key", ex);
        }
    }

    public List<CompressionJobRecord> listJobs(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + JOB_COLUMNS
                        + " FROM "
                        + TABLE_JOBS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<CompressionJobRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapJob(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list compression jobs", ex);
        }
    }

    public boolean updateJobOptimistic(CompressionJobRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_JOBS
                        + " SET document_name = ?, codec_profile = ?, target_dpi = ?, "
                        + "quality_pct = ?, preserve_text_layer = ?, source_bytes = ?, "
                        + "compression_hmac = ?, status = ?, payload_sha256 = ?, "
                        + "version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.documentName());
            ps.setString(2, updated.codecProfile().name());
            ps.setInt(3, updated.targetDpi());
            ps.setInt(4, updated.qualityPct());
            ps.setBoolean(5, updated.preserveTextLayer());
            ps.setLong(6, updated.sourceBytes());
            ps.setString(7, updated.compressionHmac());
            ps.setString(8, updated.status().name());
            ps.setString(9, updated.payloadSha256());
            ps.setInt(10, updated.version());
            ps.setTimestamp(11, Timestamp.from(updated.updatedAt()));
            ps.setString(12, updated.id());
            ps.setString(13, updated.tenantId());
            ps.setInt(14, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update compression job", ex);
        }
    }

    public boolean deleteJob(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_JOBS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete compression job", ex);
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
            ps.setString(3, usage.jobId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setLong(7, usage.sourceBytes());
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

    public List<UsageLedgerRecord> listUsage(String tenantId, String jobIdFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        boolean filterByJob = jobIdFilter != null && !jobIdFilter.isBlank();
        String sql =
                filterByJob
                        ? "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? AND job_id = ? "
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
            if (filterByJob) {
                ps.setString(2, jobIdFilter.trim());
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

    private static CompressionJobRecord mapJob(ResultSet rs) throws SQLException {
        return new CompressionJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("document_name"),
                CodecProfile.valueOf(rs.getString("codec_profile")),
                rs.getInt("target_dpi"),
                rs.getInt("quality_pct"),
                rs.getBoolean("preserve_text_layer"),
                rs.getLong("source_bytes"),
                rs.getString("compression_hmac"),
                JobStatus.valueOf(rs.getString("status")),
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
                rs.getString("job_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getLong("source_bytes"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R50CompressException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R50CompressException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R50CompressException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
