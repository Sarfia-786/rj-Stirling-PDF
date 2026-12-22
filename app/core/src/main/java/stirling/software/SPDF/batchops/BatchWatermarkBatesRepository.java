package stirling.software.SPDF.batchops;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchAuditEntry;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRecord;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.ConflictException;

@Repository
public class BatchWatermarkBatesRepository {

    private static final String DDL_STATE_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f05_state_f05 (
                id VARCHAR(64) NOT NULL,
                tenant_id VARCHAR(128) NOT NULL,
                idempotency_key VARCHAR(128) NOT NULL,
                payload_sha256 VARCHAR(64) NOT NULL,
                state VARCHAR(32) NOT NULL,
                version BIGINT NOT NULL DEFAULT 1,
                bates_prefix VARCHAR(64),
                bates_start BIGINT,
                bates_end BIGINT,
                total_pages INT NOT NULL DEFAULT 0,
                output_sha256 VARCHAR(64),
                output_hmac VARCHAR(64),
                audit_checksum VARCHAR(64),
                degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                latency_ms BIGINT NOT NULL DEFAULT 0,
                watermark_text VARCHAR(256),
                actor_id VARCHAR(128),
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (id),
                CONSTRAINT uq_rj_f05_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
            )
            """;

    private static final String DDL_AUDIT_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f05_audit_f05 (
                audit_id VARCHAR(64) NOT NULL,
                job_id VARCHAR(64) NOT NULL,
                tenant_id VARCHAR(128) NOT NULL,
                event_type VARCHAR(128) NOT NULL,
                actor_id VARCHAR(128) NOT NULL,
                detail VARCHAR(1024),
                entry_sha256 VARCHAR(64) NOT NULL,
                occurred_at TIMESTAMP NOT NULL,
                PRIMARY KEY (audit_id),
                CONSTRAINT fk_rj_f05_audit_job
                    FOREIGN KEY (job_id)
                    REFERENCES rj_stirling_pdf_core_f05_state_f05 (id)
                    ON DELETE CASCADE
            )
            """;

    private static final String DDL_ARTIFACT_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f05_artifact_f05 (
                job_id VARCHAR(64) PRIMARY KEY,
                artifact_bytes BYTEA NOT NULL,
                CONSTRAINT fk_rj_f05_artifact_job
                    FOREIGN KEY (job_id)
                    REFERENCES rj_stirling_pdf_core_f05_state_f05 (id)
                    ON DELETE CASCADE
            )
            """;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final DataSource directDataSource;
    private final AtomicBoolean ddlInitialized = new AtomicBoolean(false);
    private final Object writeLock = new Object();

    private final ConcurrentHashMap<String, BatchJobRecord> jobsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> jobIdByCompositeKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<BatchAuditEntry>> auditByJobId =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, byte[]> artifactsByJobId = new ConcurrentHashMap<>();

    @Autowired
    public BatchWatermarkBatesRepository(ObjectProvider<DataSource> dataSourceProvider) {
        this.dataSourceProvider = dataSourceProvider;
        this.directDataSource = null;
    }

    public BatchWatermarkBatesRepository(DataSource dataSource) {
        this.dataSourceProvider = null;
        this.directDataSource = dataSource;
    }

    public BatchWatermarkBatesRepository() {
        this.dataSourceProvider = null;
        this.directDataSource = null;
    }

    public BatchJobRecord saveNewJob(
            BatchJobRecord record, byte[] artifactBytes, List<BatchAuditEntry> initialAudits) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(artifactBytes, "artifactBytes must not be null");
        String compositeKey = compositeKey(record.tenantId(), record.idempotencyKey());
        synchronized (writeLock) {
            if (jobIdByCompositeKey.containsKey(compositeKey)) {
                throw new ConflictException(
                        "IDEMPOTENCY_UNIQUE_VIOLATION",
                        "Composite (tenant_id, idempotency_key) already exists");
            }
            DataSource ds = resolveDataSource();
            if (ds != null) {
                insertJobJdbc(ds, record, artifactBytes, initialAudits);
            }
            jobsById.put(record.id(), record);
            jobIdByCompositeKey.put(compositeKey, record.id());
            if (ds == null) {
                artifactsByJobId.put(record.id(), artifactBytes.clone());
            }
            CopyOnWriteArrayList<BatchAuditEntry> auditList = new CopyOnWriteArrayList<>();
            if (initialAudits != null) {
                auditList.addAll(initialAudits);
            }
            auditByJobId.put(record.id(), auditList);
            return record;
        }
    }

    public Optional<BatchJobRecord> findById(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        BatchJobRecord cached = jobsById.get(jobId);
        if (cached != null) {
            return Optional.of(cached);
        }
        DataSource ds = resolveDataSource();
        if (ds != null) {
            Optional<BatchJobRecord> fromDb = selectJobByIdJdbc(ds, jobId);
            fromDb.ifPresent(
                    rec -> {
                        jobsById.put(rec.id(), rec);
                        jobIdByCompositeKey.put(
                                compositeKey(rec.tenantId(), rec.idempotencyKey()), rec.id());
                    });
            return fromDb;
        }
        return Optional.empty();
    }

    public Optional<BatchJobRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (tenantId == null || idempotencyKey == null) {
            return Optional.empty();
        }
        String existingId = jobIdByCompositeKey.get(compositeKey(tenantId, idempotencyKey));
        if (existingId != null) {
            return findById(existingId);
        }
        DataSource ds = resolveDataSource();
        if (ds != null) {
            Optional<BatchJobRecord> fromDb =
                    selectJobByCompositeKeyJdbc(ds, tenantId, idempotencyKey);
            fromDb.ifPresent(
                    rec -> {
                        jobsById.put(rec.id(), rec);
                        jobIdByCompositeKey.put(
                                compositeKey(rec.tenantId(), rec.idempotencyKey()), rec.id());
                    });
            return fromDb;
        }
        return Optional.empty();
    }

    public Optional<byte[]> findArtifactBytes(String tenantId, String jobId) {
        if (tenantId == null || tenantId.isBlank() || jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        DataSource ds = resolveDataSource();
        if (ds == null) {
            return findById(jobId)
                    .filter(record -> tenantId.equals(record.tenantId()))
                    .map(record -> artifactsByJobId.get(jobId))
                    .map(byte[]::clone);
        }
        String sql =
                """
                SELECT artifact.artifact_bytes
                  FROM rj_stirling_pdf_core_f05_artifact_f05 artifact
                  JOIN rj_stirling_pdf_core_f05_state_f05 job ON artifact.job_id = job.id
                 WHERE job.tenant_id = ? AND job.id = ?
                """;
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            try (PreparedStatement query = conn.prepareStatement(sql)) {
                query.setString(1, tenantId);
                query.setString(2, jobId);
                try (ResultSet rows = query.executeQuery()) {
                    return rows.next() ? Optional.of(rows.getBytes(1)) : Optional.empty();
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to read batch artifact", ex);
        }
    }

    public List<BatchAuditEntry> findAuditEntries(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return List.of();
        }
        CopyOnWriteArrayList<BatchAuditEntry> cached = auditByJobId.get(jobId);
        if (cached != null) {
            return List.copyOf(cached);
        }
        DataSource ds = resolveDataSource();
        if (ds != null) {
            List<BatchAuditEntry> fromDb = selectAuditsByJobIdJdbc(ds, jobId);
            if (!fromDb.isEmpty()) {
                auditByJobId.put(jobId, new CopyOnWriteArrayList<>(fromDb));
            }
            return fromDb;
        }
        return List.of();
    }

    public BatchJobRecord updateStateWithOptimisticLock(
            String jobId,
            String tenantId,
            long expectedVersion,
            String newState,
            String newAuditChecksum,
            Instant updatedAt,
            BatchAuditEntry auditEntry) {
        synchronized (writeLock) {
            BatchJobRecord current = findById(jobId).orElse(null);
            if (current == null) {
                throw new BatchWatermarkBatesModels.NotFoundException(
                        "JOB_NOT_FOUND", "Batch job not found: " + jobId);
            }
            if (!current.tenantId().equals(tenantId)) {
                throw new BatchWatermarkBatesModels.ForbiddenTenantException(
                        "CROSS_TENANT_FORBIDDEN",
                        "Cannot modify batch job owned by another tenant");
            }
            if (current.version() != expectedVersion) {
                throw new ConflictException(
                        "OPTIMISTIC_LOCK_CONFLICT",
                        "Expected version "
                                + expectedVersion
                                + " does not match current version "
                                + current.version());
            }
            long nextVersion = current.version() + 1L;
            DataSource ds = resolveDataSource();
            if (ds != null) {
                updateStateJdbc(
                        ds,
                        jobId,
                        tenantId,
                        expectedVersion,
                        nextVersion,
                        newState,
                        newAuditChecksum,
                        updatedAt,
                        auditEntry);
            }
            BatchJobRecord updated =
                    new BatchJobRecord(
                            current.id(),
                            current.tenantId(),
                            current.idempotencyKey(),
                            current.payloadSha256(),
                            newState,
                            nextVersion,
                            current.batesPrefix(),
                            current.batesStart(),
                            current.batesEnd(),
                            current.totalPages(),
                            current.outputSha256(),
                            current.outputHmac(),
                            newAuditChecksum,
                            current.degradedFallbackUsed(),
                            current.latencyMs(),
                            current.watermarkText(),
                            current.actorId(),
                            current.createdAt(),
                            updatedAt);
            jobsById.put(jobId, updated);
            if (auditEntry != null) {
                auditByJobId
                        .computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>())
                        .add(auditEntry);
            }
            return updated;
        }
    }

    public boolean deleteCascade(String jobId, String tenantId) {
        synchronized (writeLock) {
            BatchJobRecord existing = findById(jobId).orElse(null);
            if (existing == null) {
                return false;
            }
            if (!existing.tenantId().equals(tenantId)) {
                throw new BatchWatermarkBatesModels.ForbiddenTenantException(
                        "CROSS_TENANT_FORBIDDEN",
                        "Cannot delete batch job owned by another tenant");
            }
            DataSource ds = resolveDataSource();
            if (ds != null) {
                deleteCascadeJdbc(ds, jobId, tenantId);
            }
            jobsById.remove(jobId);
            jobIdByCompositeKey.remove(
                    compositeKey(existing.tenantId(), existing.idempotencyKey()), jobId);
            auditByJobId.remove(jobId);
            artifactsByJobId.remove(jobId);
            return true;
        }
    }

    private DataSource resolveDataSource() {
        if (directDataSource != null) {
            return directDataSource;
        }
        return dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
    }

    private void ensureDdlInitialized(Connection conn) throws SQLException {
        if (ddlInitialized.get()) {
            return;
        }
        synchronized (ddlInitialized) {
            if (ddlInitialized.get()) {
                return;
            }
            try (Statement stmt = conn.createStatement()) {
                try {
                    stmt.execute(
                            """
                            SELECT job.id, audit.audit_id, artifact.job_id
                              FROM rj_stirling_pdf_core_f05_state_f05 job
                              CROSS JOIN rj_stirling_pdf_core_f05_audit_f05 audit
                              CROSS JOIN rj_stirling_pdf_core_f05_artifact_f05 artifact
                             WHERE 1 = 0
                            """);
                } catch (SQLException probeFailure) {
                    String state = probeFailure.getSQLState();
                    if (!"42P01".equals(state)
                            && !"42S02".equals(state)
                            && !"42S04".equals(state)) {
                        throw probeFailure;
                    }
                    stmt.execute(DDL_STATE_TABLE);
                    stmt.execute(DDL_AUDIT_TABLE);
                    stmt.execute(DDL_ARTIFACT_TABLE);
                }
            }
            ddlInitialized.set(true);
        }
    }

    private void insertJobJdbc(
            DataSource ds,
            BatchJobRecord record,
            byte[] artifactBytes,
            List<BatchAuditEntry> initialAudits) {
        String insertStateSql =
                """
                INSERT INTO rj_stirling_pdf_core_f05_state_f05 (
                    id, tenant_id, idempotency_key, payload_sha256, state, version,
                    bates_prefix, bates_start, bates_end, total_pages,
                    output_sha256, output_hmac, audit_checksum,
                    degraded_fallback_used, latency_ms, watermark_text, actor_id,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String insertAuditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f05_audit_f05 (
                    audit_id, job_id, tenant_id, event_type, actor_id, detail, entry_sha256, occurred_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(insertStateSql)) {
                    ps.setString(1, record.id());
                    ps.setString(2, record.tenantId());
                    ps.setString(3, record.idempotencyKey());
                    ps.setString(4, record.payloadSha256());
                    ps.setString(5, record.state());
                    ps.setLong(6, record.version());
                    ps.setString(7, record.batesPrefix());
                    ps.setLong(8, record.batesStart());
                    ps.setLong(9, record.batesEnd());
                    ps.setInt(10, record.totalPages());
                    ps.setString(11, record.outputSha256());
                    ps.setString(12, record.outputHmac());
                    ps.setString(13, record.auditChecksum());
                    ps.setBoolean(14, record.degradedFallbackUsed());
                    ps.setLong(15, record.latencyMs());
                    ps.setString(16, record.watermarkText());
                    ps.setString(17, record.actorId());
                    ps.setTimestamp(18, Timestamp.from(record.createdAt()));
                    ps.setTimestamp(19, Timestamp.from(record.updatedAt()));
                    ps.executeUpdate();
                }
                if (initialAudits != null && !initialAudits.isEmpty()) {
                    try (PreparedStatement ps = conn.prepareStatement(insertAuditSql)) {
                        for (BatchAuditEntry entry : initialAudits) {
                            ps.setString(1, entry.auditId());
                            ps.setString(2, entry.jobId());
                            ps.setString(3, entry.tenantId());
                            ps.setString(4, entry.eventType());
                            ps.setString(5, entry.actorId());
                            ps.setString(6, entry.detail());
                            ps.setString(7, entry.entrySha256());
                            ps.setTimestamp(8, Timestamp.from(entry.occurredAt()));
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }
                try (PreparedStatement artifact =
                        conn.prepareStatement(
                                "INSERT INTO rj_stirling_pdf_core_f05_artifact_f05"
                                        + " (job_id, artifact_bytes) VALUES (?, ?)")) {
                    artifact.setString(1, record.id());
                    artifact.setBytes(2, artifactBytes);
                    artifact.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    throw new ConflictException(
                            "IDEMPOTENCY_UNIQUE_VIOLATION",
                            "Composite (tenant_id, idempotency_key) already exists");
                }
                throw new IllegalStateException("Failed to persist batch job state", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database connection error during job insert", ex);
        }
    }

    private Optional<BatchJobRecord> selectJobByIdJdbc(DataSource ds, String jobId) {
        String sql = "SELECT * FROM rj_stirling_pdf_core_f05_state_f05 WHERE id = ?";
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, jobId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(mapJobRow(rs));
                    }
                }
            }
            return Optional.empty();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query batch job by id", ex);
        }
    }

    private Optional<BatchJobRecord> selectJobByCompositeKeyJdbc(
            DataSource ds, String tenantId, String idempotencyKey) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f05_state_f05 WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, tenantId);
                ps.setString(2, idempotencyKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(mapJobRow(rs));
                    }
                }
            }
            return Optional.empty();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query batch job by idempotency key", ex);
        }
    }

    private List<BatchAuditEntry> selectAuditsByJobIdJdbc(DataSource ds, String jobId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_core_f05_audit_f05 WHERE job_id = ? ORDER BY occurred_at ASC";
        List<BatchAuditEntry> results = new ArrayList<>();
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, jobId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        results.add(
                                new BatchAuditEntry(
                                        rs.getString("audit_id"),
                                        rs.getString("job_id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("event_type"),
                                        rs.getString("actor_id"),
                                        rs.getString("detail"),
                                        rs.getString("entry_sha256"),
                                        rs.getTimestamp("occurred_at").toInstant()));
                    }
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query audit entries", ex);
        }
    }

    private void updateStateJdbc(
            DataSource ds,
            String jobId,
            String tenantId,
            long expectedVersion,
            long nextVersion,
            String newState,
            String newAuditChecksum,
            Instant updatedAt,
            BatchAuditEntry auditEntry) {
        String updateSql =
                """
                UPDATE rj_stirling_pdf_core_f05_state_f05
                SET state = ?, version = ?, audit_checksum = ?, updated_at = ?
                WHERE id = ? AND tenant_id = ? AND version = ?
                """;
        String insertAuditSql =
                """
                INSERT INTO rj_stirling_pdf_core_f05_audit_f05 (
                    audit_id, job_id, tenant_id, event_type, actor_id, detail, entry_sha256, occurred_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, newState);
                    ps.setLong(2, nextVersion);
                    ps.setString(3, newAuditChecksum);
                    ps.setTimestamp(4, Timestamp.from(updatedAt));
                    ps.setString(5, jobId);
                    ps.setString(6, tenantId);
                    ps.setLong(7, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }
                if (updatedRows == 0) {
                    conn.rollback();
                    throw new ConflictException(
                            "OPTIMISTIC_LOCK_CONFLICT",
                            "Concurrent update detected for job " + jobId);
                }
                if (auditEntry != null) {
                    try (PreparedStatement ps = conn.prepareStatement(insertAuditSql)) {
                        ps.setString(1, auditEntry.auditId());
                        ps.setString(2, auditEntry.jobId());
                        ps.setString(3, auditEntry.tenantId());
                        ps.setString(4, auditEntry.eventType());
                        ps.setString(5, auditEntry.actorId());
                        ps.setString(6, auditEntry.detail());
                        ps.setString(7, auditEntry.entrySha256());
                        ps.setTimestamp(8, Timestamp.from(auditEntry.occurredAt()));
                        ps.executeUpdate();
                    }
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to update batch job state", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database connection error during job update", ex);
        }
    }

    private void deleteCascadeJdbc(DataSource ds, String jobId, String tenantId) {
        String deleteAuditSql =
                "DELETE FROM rj_stirling_pdf_core_f05_audit_f05 WHERE job_id = ? AND tenant_id = ?";
        String deleteStateSql =
                "DELETE FROM rj_stirling_pdf_core_f05_state_f05 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = ds.getConnection()) {
            ensureDdlInitialized(conn);
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(deleteAuditSql)) {
                    ps.setString(1, jobId);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(deleteStateSql)) {
                    ps.setString(1, jobId);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to cascade delete batch job", ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database connection error during cascade delete", ex);
        }
    }

    private static BatchJobRecord mapJobRow(ResultSet rs) throws SQLException {
        return new BatchJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getString("bates_prefix"),
                rs.getLong("bates_start"),
                rs.getLong("bates_end"),
                rs.getInt("total_pages"),
                rs.getString("output_sha256"),
                rs.getString("output_hmac"),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                rs.getString("watermark_text"),
                rs.getString("actor_id"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static String compositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        return "23505".equals(ex.getSQLState());
    }
}
