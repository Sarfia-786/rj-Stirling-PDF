package stirling.software.SPDF.r64asyncgrpc;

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

import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.AsyncGrpcJobRecord;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.JobStatus;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.PriorityClass;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.R64AsyncGrpcException;
import stirling.software.SPDF.r64asyncgrpc.R64AsyncGrpcModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F64 async gRPC/S3 jobs and immutable usage ledger. Uses a real
 * injected DataSource with strict tenant scoping and no in-memory fallback.
 */
@Repository
public class R64AsyncGrpcRepository {

    private static final String TABLE_JOBS = "rj_stirling_pdf_async_grpc_jobs_f64";
    private static final String TABLE_USAGE = "rj_stirling_pdf_async_grpc_usage_f64";

    private static final String JOB_COLUMNS =
            "id, tenant_id, idempotency_key, pipeline_name, input_s3_uri, output_s3_uri, "
                    + "worker_concurrency, priority_class, job_hmac, status, payload_sha256, "
                    + "version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, job_id, operation, actor_id, idempotency_key, worker_concurrency, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R64AsyncGrpcRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public AsyncGrpcJobRecord insertJob(AsyncGrpcJobRecord job) {
        String sql =
                "INSERT INTO "
                        + TABLE_JOBS
                        + " ("
                        + JOB_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, job.id());
            ps.setString(2, job.tenantId());
            ps.setString(3, job.idempotencyKey());
            ps.setString(4, job.pipelineName());
            ps.setString(5, job.inputS3Uri());
            ps.setString(6, job.outputS3Uri());
            ps.setInt(7, job.workerConcurrency());
            ps.setString(8, job.priorityClass().name());
            ps.setString(9, job.jobHmac());
            ps.setString(10, job.status().name());
            ps.setString(11, job.payloadSha256());
            ps.setInt(12, job.version());
            ps.setString(13, job.createdBy());
            ps.setTimestamp(14, Timestamp.from(job.createdAt()));
            ps.setTimestamp(15, Timestamp.from(job.updatedAt()));
            ps.executeUpdate();
            return job;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert async gRPC/S3 job", ex);
        }
    }

    public Optional<AsyncGrpcJobRecord> findJobById(String tenantId, String id) {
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
            throw translateSqlException("Failed to read async gRPC/S3 job", ex);
        }
    }

    public Optional<AsyncGrpcJobRecord> findJobByIdempotencyKey(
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
            throw translateSqlException("Failed to query async gRPC/S3 job by idempotency key", ex);
        }
    }

    public List<AsyncGrpcJobRecord> listJobs(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + JOB_COLUMNS
                        + " FROM "
                        + TABLE_JOBS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<AsyncGrpcJobRecord> results = new ArrayList<>();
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
            throw translateSqlException("Failed to list async gRPC/S3 jobs", ex);
        }
    }

    public boolean updateJobOptimistic(AsyncGrpcJobRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_JOBS
                        + " SET pipeline_name = ?, input_s3_uri = ?, output_s3_uri = ?, "
                        + "worker_concurrency = ?, priority_class = ?, job_hmac = ?, status = ?, "
                        + "payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.pipelineName());
            ps.setString(2, updated.inputS3Uri());
            ps.setString(3, updated.outputS3Uri());
            ps.setInt(4, updated.workerConcurrency());
            ps.setString(5, updated.priorityClass().name());
            ps.setString(6, updated.jobHmac());
            ps.setString(7, updated.status().name());
            ps.setString(8, updated.payloadSha256());
            ps.setInt(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.id());
            ps.setString(12, updated.tenantId());
            ps.setInt(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update async gRPC/S3 job", ex);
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
            throw translateSqlException("Failed to delete async gRPC/S3 job", ex);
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
            ps.setInt(7, usage.workerConcurrency());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to append async gRPC/S3 usage ledger record", ex);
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
            throw translateSqlException("Failed to list async gRPC/S3 usage ledger records", ex);
        }
    }

    private static AsyncGrpcJobRecord mapJob(ResultSet rs) throws SQLException {
        return new AsyncGrpcJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("pipeline_name"),
                rs.getString("input_s3_uri"),
                rs.getString("output_s3_uri"),
                rs.getInt("worker_concurrency"),
                PriorityClass.valueOf(rs.getString("priority_class")),
                rs.getString("job_hmac"),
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
                rs.getInt("worker_concurrency"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R64AsyncGrpcException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R64AsyncGrpcException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R64AsyncGrpcException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
