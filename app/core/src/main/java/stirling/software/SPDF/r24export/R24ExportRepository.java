package stirling.software.SPDF.r24export;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r24export.R24ExportModels.CreateJobOutcome;
import stirling.software.SPDF.r24export.R24ExportModels.ExportEventRecord;
import stirling.software.SPDF.r24export.R24ExportModels.ExportJobRecord;
import stirling.software.SPDF.r24export.R24ExportModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F24 export jobs, cascading events, and immutable usage ledger,
 * with a thread-safe {@link ConcurrentHashMap} fallback when no {@link DataSource} is configured.
 */
@Repository
public class R24ExportRepository {

    public static final class IdempotencyConflictException extends RuntimeException {
        public static final String CODE = "IDEMPOTENCY_CONFLICT";

        public IdempotencyConflictException(String message) {
            super(message);
        }
    }

    public static final class VersionConflictException extends RuntimeException {
        public static final String CODE = "VERSION_CONFLICT";

        public VersionConflictException(String message) {
            super(message);
        }
    }

    public static final class ResourceNotFoundException extends RuntimeException {
        public static final String CODE = "EXPORT_JOB_NOT_FOUND";

        public ResourceNotFoundException(String message) {
            super(message);
        }
    }

    private final DataSource dataSource;

    // Fallback in-memory stores for no-DataSource unit tests
    private final ConcurrentHashMap<String, ExportJobRecord> jobsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<ExportEventRecord>> eventsByJobId =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> immutableUsageLedger =
            new CopyOnWriteArrayList<>();
    private final Object memLock = new Object();

    @Autowired
    public R24ExportRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public R24ExportRepository() {
        this(null);
    }

    public CreateJobOutcome createJob(
            ExportJobRecord job, ExportEventRecord initialEvent, UsageLedgerRecord usageRecord) {
        Objects.requireNonNull(job, "job must not be null");
        if (dataSource != null) {
            return createJobJdbc(job, initialEvent, usageRecord);
        }
        return createJobInMemory(job, initialEvent, usageRecord);
    }

    public List<ExportJobRecord> listJobs(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (dataSource != null) {
            return listJobsJdbc(tenantId);
        }
        List<ExportJobRecord> result = new ArrayList<>();
        for (ExportJobRecord job : jobsById.values()) {
            if (tenantId.equals(job.tenantId())) {
                result.add(job);
            }
        }
        result.sort(Comparator.comparing(ExportJobRecord::createdAt).reversed());
        return result;
    }

    public Optional<ExportJobRecord> findJobById(String tenantId, String jobId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(jobId, "jobId must not be null");
        if (dataSource != null) {
            return findJobByIdJdbc(tenantId, jobId);
        }
        ExportJobRecord job = jobsById.get(jobId);
        if (job == null || !tenantId.equals(job.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(job);
    }

    public ExportJobRecord updateJobStatus(
            String tenantId,
            String jobId,
            long expectedVersion,
            String nextStatus,
            int pageCount,
            long renderLatencyMs,
            boolean degradedMode,
            Instant updatedAt,
            ExportEventRecord transitionEvent,
            UsageLedgerRecord usageRecord) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(jobId, "jobId must not be null");
        if (dataSource != null) {
            return updateJobStatusJdbc(
                    tenantId,
                    jobId,
                    expectedVersion,
                    nextStatus,
                    pageCount,
                    renderLatencyMs,
                    degradedMode,
                    updatedAt,
                    transitionEvent,
                    usageRecord);
        }
        return updateJobStatusInMemory(
                tenantId,
                jobId,
                expectedVersion,
                nextStatus,
                pageCount,
                renderLatencyMs,
                degradedMode,
                updatedAt,
                transitionEvent,
                usageRecord);
    }

    public boolean deleteJob(String tenantId, String jobId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(jobId, "jobId must not be null");
        if (dataSource != null) {
            return deleteJobJdbc(tenantId, jobId);
        }
        synchronized (memLock) {
            ExportJobRecord existing = jobsById.get(jobId);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                return false;
            }
            jobsById.remove(jobId);
            idempotencyIndex.remove(idemKey(tenantId, existing.idempotencyKey()));
            eventsByJobId.remove(jobId);
            // Immutable usage ledger is intentionally never deleted.
            return true;
        }
    }

    public List<ExportEventRecord> listEventsForJob(String tenantId, String jobId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(jobId, "jobId must not be null");
        if (dataSource != null) {
            return listEventsForJobJdbc(tenantId, jobId);
        }
        CopyOnWriteArrayList<ExportEventRecord> events = eventsByJobId.get(jobId);
        if (events == null) {
            return List.of();
        }
        List<ExportEventRecord> filtered = new ArrayList<>();
        for (ExportEventRecord event : events) {
            if (tenantId.equals(event.tenantId())) {
                filtered.add(event);
            }
        }
        filtered.sort(Comparator.comparing(ExportEventRecord::createdAt).reversed());
        return filtered;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (dataSource != null) {
            return listUsageJdbc(tenantId);
        }
        List<UsageLedgerRecord> result = new ArrayList<>();
        for (UsageLedgerRecord record : immutableUsageLedger) {
            if (tenantId.equals(record.tenantId())) {
                result.add(record);
            }
        }
        result.sort(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed());
        return result;
    }

    private CreateJobOutcome createJobInMemory(
            ExportJobRecord job, ExportEventRecord initialEvent, UsageLedgerRecord usageRecord) {
        synchronized (memLock) {
            String compositeKey = idemKey(job.tenantId(), job.idempotencyKey());
            String existingId = idempotencyIndex.get(compositeKey);
            if (existingId != null) {
                ExportJobRecord existing = jobsById.get(existingId);
                if (existing != null) {
                    if (existing.payloadSha256().equals(job.payloadSha256())) {
                        return new CreateJobOutcome(existing, true);
                    }
                    throw new IdempotencyConflictException(
                            "Idempotency key already used with a divergent payload for tenant "
                                    + job.tenantId());
                }
            }
            jobsById.put(job.id(), job);
            idempotencyIndex.put(compositeKey, job.id());
            if (initialEvent != null) {
                eventsByJobId
                        .computeIfAbsent(job.id(), k -> new CopyOnWriteArrayList<>())
                        .add(initialEvent);
            }
            if (usageRecord != null) {
                immutableUsageLedger.add(usageRecord);
            }
            return new CreateJobOutcome(job, false);
        }
    }

    private ExportJobRecord updateJobStatusInMemory(
            String tenantId,
            String jobId,
            long expectedVersion,
            String nextStatus,
            int pageCount,
            long renderLatencyMs,
            boolean degradedMode,
            Instant updatedAt,
            ExportEventRecord transitionEvent,
            UsageLedgerRecord usageRecord) {
        synchronized (memLock) {
            ExportJobRecord existing = jobsById.get(jobId);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                throw new ResourceNotFoundException("Export job not found: " + jobId);
            }
            if (existing.version() != expectedVersion) {
                throw new VersionConflictException(
                        "Version mismatch for export job "
                                + jobId
                                + ": expected "
                                + expectedVersion
                                + ", current "
                                + existing.version());
            }
            ExportJobRecord updated =
                    new ExportJobRecord(
                            existing.id(),
                            existing.tenantId(),
                            existing.idempotencyKey(),
                            existing.templateName(),
                            existing.exportFormat(),
                            existing.brandProfile(),
                            existing.astJson(),
                            existing.renderedHtml(),
                            existing.renderedHtmlSha256(),
                            existing.pdfaProfile(),
                            nextStatus,
                            pageCount,
                            renderLatencyMs,
                            degradedMode,
                            existing.payloadSha256(),
                            existing.version() + 1L,
                            existing.createdBy(),
                            existing.createdAt(),
                            updatedAt);
            jobsById.put(jobId, updated);
            if (transitionEvent != null) {
                eventsByJobId
                        .computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>())
                        .add(transitionEvent);
            }
            if (usageRecord != null) {
                immutableUsageLedger.add(usageRecord);
            }
            return updated;
        }
    }

    private CreateJobOutcome createJobJdbc(
            ExportJobRecord job, ExportEventRecord initialEvent, UsageLedgerRecord usageRecord) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<ExportJobRecord> existingOpt =
                        findJobByIdempotencyKeyJdbc(conn, job.tenantId(), job.idempotencyKey());
                if (existingOpt.isPresent()) {
                    ExportJobRecord existing = existingOpt.get();
                    conn.rollback();
                    if (existing.payloadSha256().equals(job.payloadSha256())) {
                        return new CreateJobOutcome(existing, true);
                    }
                    throw new IdempotencyConflictException(
                            "Idempotency key already used with a divergent payload for tenant "
                                    + job.tenantId());
                }

                String insertJobSql =
                        "INSERT INTO rj_stirling_pdf_document_export_jobs_f24 "
                                + "(id, tenant_id, idempotency_key, template_name, export_format, "
                                + "brand_profile, ast_json, rendered_html_sha256, pdfa_profile, "
                                + "job_status, page_count, render_latency_ms, degraded_mode, "
                                + "payload_sha256, version, created_by, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement ps = conn.prepareStatement(insertJobSql)) {
                    ps.setString(1, job.id());
                    ps.setString(2, job.tenantId());
                    ps.setString(3, job.idempotencyKey());
                    ps.setString(4, job.templateName());
                    ps.setString(5, job.exportFormat());
                    ps.setString(6, job.brandProfile());
                    ps.setString(7, job.astJson());
                    ps.setString(8, job.renderedHtmlSha256());
                    ps.setString(9, job.pdfaProfile());
                    ps.setString(10, job.jobStatus());
                    ps.setInt(11, job.pageCount());
                    ps.setLong(12, job.renderLatencyMs());
                    ps.setBoolean(13, job.degradedMode());
                    ps.setString(14, job.payloadSha256());
                    ps.setLong(15, job.version());
                    ps.setString(16, job.createdBy());
                    ps.setTimestamp(17, Timestamp.from(job.createdAt()));
                    ps.setTimestamp(18, Timestamp.from(job.updatedAt()));
                    ps.executeUpdate();
                }

                if (initialEvent != null) {
                    insertEventJdbc(conn, initialEvent);
                }
                if (usageRecord != null) {
                    insertUsageJdbc(conn, usageRecord);
                }
                conn.commit();
                return new CreateJobOutcome(job, false);
            } catch (RuntimeException | SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                if (ex instanceof IdempotencyConflictException ice) {
                    throw ice;
                }
                throw new IllegalStateException("Failed to create R24 export job in database", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire JDBC connection for R24 export", ex);
        }
    }

    private Optional<ExportJobRecord> findJobByIdempotencyKeyJdbc(
            Connection conn, String tenantId, String idempotencyKey) throws SQLException {
        String sql =
                "SELECT id, tenant_id, idempotency_key, template_name, export_format, "
                        + "brand_profile, ast_json, rendered_html_sha256, pdfa_profile, "
                        + "job_status, page_count, render_latency_ms, degraded_mode, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_document_export_jobs_f24 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapJobRow(rs));
            }
        }
    }

    private List<ExportJobRecord> listJobsJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, template_name, export_format, "
                        + "brand_profile, ast_json, rendered_html_sha256, pdfa_profile, "
                        + "job_status, page_count, render_latency_ms, degraded_mode, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_document_export_jobs_f24 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<ExportJobRecord> jobs = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    jobs.add(mapJobRow(rs));
                }
            }
            return jobs;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list R24 export jobs", ex);
        }
    }

    private Optional<ExportJobRecord> findJobByIdJdbc(String tenantId, String jobId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, template_name, export_format, "
                        + "brand_profile, ast_json, rendered_html_sha256, pdfa_profile, "
                        + "job_status, page_count, render_latency_ms, degraded_mode, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_document_export_jobs_f24 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapJobRow(rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to fetch R24 export job", ex);
        }
    }

    private ExportJobRecord updateJobStatusJdbc(
            String tenantId,
            String jobId,
            long expectedVersion,
            String nextStatus,
            int pageCount,
            long renderLatencyMs,
            boolean degradedMode,
            Instant updatedAt,
            ExportEventRecord transitionEvent,
            UsageLedgerRecord usageRecord) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                String updateSql =
                        "UPDATE rj_stirling_pdf_document_export_jobs_f24 "
                                + "SET job_status = ?, page_count = ?, render_latency_ms = ?, "
                                + "degraded_mode = ?, version = version + 1, updated_at = ? "
                                + "WHERE id = ? AND tenant_id = ? AND version = ?";
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, nextStatus);
                    ps.setInt(2, pageCount);
                    ps.setLong(3, renderLatencyMs);
                    ps.setBoolean(4, degradedMode);
                    ps.setTimestamp(5, Timestamp.from(updatedAt));
                    ps.setString(6, jobId);
                    ps.setString(7, tenantId);
                    ps.setLong(8, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }

                if (updatedRows == 0) {
                    Optional<ExportJobRecord> existing = findJobByIdJdbc(tenantId, jobId);
                    conn.rollback();
                    if (existing.isEmpty()) {
                        throw new ResourceNotFoundException("Export job not found: " + jobId);
                    }
                    throw new VersionConflictException(
                            "Version mismatch for export job "
                                    + jobId
                                    + ": expected "
                                    + expectedVersion
                                    + ", current "
                                    + existing.get().version());
                }

                if (transitionEvent != null) {
                    insertEventJdbc(conn, transitionEvent);
                }
                if (usageRecord != null) {
                    insertUsageJdbc(conn, usageRecord);
                }
                conn.commit();
                return findJobByIdJdbc(tenantId, jobId)
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "Updated export job missing after commit: "
                                                        + jobId));
            } catch (RuntimeException | SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                if (ex instanceof ResourceNotFoundException
                        || ex instanceof VersionConflictException) {
                    throw (RuntimeException) ex;
                }
                throw new IllegalStateException("Failed to update R24 export job status", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire JDBC connection for update", ex);
        }
    }

    private boolean deleteJobJdbc(String tenantId, String jobId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_document_export_jobs_f24 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, jobId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete R24 export job", ex);
        }
    }

    private List<ExportEventRecord> listEventsForJobJdbc(String tenantId, String jobId) {
        String sql =
                "SELECT id, job_id, tenant_id, event_type, event_source, spec_version, "
                        + "from_status, to_status, actor_id, correlation_id, payload_json, "
                        + "created_at "
                        + "FROM rj_stirling_pdf_document_export_events_f24 "
                        + "WHERE tenant_id = ? AND job_id = ? ORDER BY created_at DESC";
        List<ExportEventRecord> events = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(
                            new ExportEventRecord(
                                    rs.getString("id"),
                                    rs.getString("job_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("event_type"),
                                    rs.getString("event_source"),
                                    rs.getString("spec_version"),
                                    rs.getString("from_status"),
                                    rs.getString("to_status"),
                                    rs.getString("actor_id"),
                                    rs.getString("correlation_id"),
                                    rs.getString("payload_json"),
                                    rs.getTimestamp("created_at").toInstant()));
                }
            }
            return events;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list R24 export events", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, job_id, operation_type, export_format, page_count, "
                        + "render_latency_ms, degraded_mode, actor_id, recorded_at "
                        + "FROM rj_stirling_pdf_document_export_usage_f24 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC";
        List<UsageLedgerRecord> usage = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    usage.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("job_id"),
                                    rs.getString("operation_type"),
                                    rs.getString("export_format"),
                                    rs.getInt("page_count"),
                                    rs.getLong("render_latency_ms"),
                                    rs.getBoolean("degraded_mode"),
                                    rs.getString("actor_id"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return usage;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list R24 export usage ledger", ex);
        }
    }

    private void insertEventJdbc(Connection conn, ExportEventRecord event) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_document_export_events_f24 "
                        + "(id, job_id, tenant_id, event_type, event_source, spec_version, "
                        + "from_status, to_status, actor_id, correlation_id, payload_json, "
                        + "created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.id());
            ps.setString(2, event.jobId());
            ps.setString(3, event.tenantId());
            ps.setString(4, event.eventType());
            ps.setString(5, event.eventSource());
            ps.setString(6, event.specVersion());
            ps.setString(7, event.fromStatus());
            ps.setString(8, event.toStatus());
            ps.setString(9, event.actorId());
            ps.setString(10, event.correlationId());
            ps.setString(11, event.payloadJson());
            ps.setTimestamp(12, Timestamp.from(event.createdAt()));
            ps.executeUpdate();
        }
    }

    private void insertUsageJdbc(Connection conn, UsageLedgerRecord record) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_document_export_usage_f24 "
                        + "(id, tenant_id, job_id, operation_type, export_format, page_count, "
                        + "render_latency_ms, degraded_mode, actor_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.jobId());
            ps.setString(4, record.operationType());
            ps.setString(5, record.exportFormat());
            ps.setInt(6, record.pageCount());
            ps.setLong(7, record.renderLatencyMs());
            ps.setBoolean(8, record.degradedMode());
            ps.setString(9, record.actorId());
            ps.setTimestamp(10, Timestamp.from(record.recordedAt()));
            ps.executeUpdate();
        }
    }

    private ExportJobRecord mapJobRow(ResultSet rs) throws SQLException {
        return new ExportJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("template_name"),
                rs.getString("export_format"),
                rs.getString("brand_profile"),
                rs.getString("ast_json"),
                null,
                rs.getString("rendered_html_sha256"),
                rs.getString("pdfa_profile"),
                rs.getString("job_status"),
                rs.getInt("page_count"),
                rs.getLong("render_latency_ms"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static String idemKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }
}
