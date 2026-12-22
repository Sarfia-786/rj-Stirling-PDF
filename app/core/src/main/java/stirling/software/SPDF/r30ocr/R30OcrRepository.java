package stirling.software.SPDF.r30ocr;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r30ocr.R30OcrModels.CreateOcrOutcome;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrChunkRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrJobRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.R30OcrException;
import stirling.software.SPDF.r30ocr.R30OcrModels.UsageLedgerRecord;

/**
 * Persistence repository for R43-F30 OCR attachment jobs, cascading chunks, and immutable usage
 * ledger. Uses real JDBC prepared statements when a {@link DataSource} bean is present, with a
 * thread-safe {@link ConcurrentHashMap} fallback for isolated unit tests.
 */
@Repository
public class R30OcrRepository {

    public static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String CODE_VERSION_CONFLICT = "VERSION_CONFLICT";
    public static final String CODE_NOT_FOUND = "NOT_FOUND";

    private final DataSource dataSource;

    private final ConcurrentHashMap<String, OcrJobRecord> jobsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> jobIdByTenantAndIdem =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<OcrChunkRecord>> chunksByJobId =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> usageLedger =
            new CopyOnWriteArrayList<>();

    public R30OcrRepository() {
        this(null);
    }

    @Autowired
    public R30OcrRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public CreateOcrOutcome createIdempotent(OcrJobRecord job, UsageLedgerRecord usageEntry) {
        if (dataSource != null) {
            return createIdempotentJdbc(job, usageEntry);
        }
        return createIdempotentInMemory(job, usageEntry);
    }

    public Optional<OcrJobRecord> findById(String tenantId, String jobId) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, jobId);
        }
        OcrJobRecord rec = jobsById.get(jobId);
        if (rec == null || !tenantId.equals(rec.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(withChunks(rec, chunksByJobId.getOrDefault(jobId, List.of())));
    }

    public List<OcrJobRecord> listByTenant(String tenantId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        if (dataSource != null) {
            return listByTenantJdbc(tenantId, safeLimit);
        }
        return jobsById.values().stream()
                .filter(j -> tenantId.equals(j.tenantId()))
                .sorted(Comparator.comparing(OcrJobRecord::createdAt).reversed())
                .limit(safeLimit)
                .map(j -> withChunks(j, chunksByJobId.getOrDefault(j.id(), List.of())))
                .toList();
    }

    public List<OcrChunkRecord> findChunksByJobId(String tenantId, String jobId) {
        if (dataSource != null) {
            return findChunksByJobIdJdbc(tenantId, jobId);
        }
        List<OcrChunkRecord> chunks = chunksByJobId.get(jobId);
        if (chunks == null) {
            return List.of();
        }
        return chunks.stream()
                .filter(c -> tenantId.equals(c.tenantId()))
                .sorted(Comparator.comparingInt(OcrChunkRecord::chunkIndex))
                .toList();
    }

    public OcrJobRecord updateOptimistic(
            String tenantId,
            String jobId,
            long expectedVersion,
            String status,
            String languageCode,
            String extractedText,
            boolean quarantined,
            List<OcrChunkRecord> replacementChunks,
            String actorId,
            Instant updatedAt) {
        if (dataSource != null) {
            return updateOptimisticJdbc(
                    tenantId,
                    jobId,
                    expectedVersion,
                    status,
                    languageCode,
                    extractedText,
                    quarantined,
                    replacementChunks,
                    actorId,
                    updatedAt);
        }
        return updateOptimisticInMemory(
                tenantId,
                jobId,
                expectedVersion,
                status,
                languageCode,
                extractedText,
                quarantined,
                replacementChunks,
                actorId,
                updatedAt);
    }

    public boolean deleteCascade(String tenantId, String jobId, String actorId, Instant deletedAt) {
        if (dataSource != null) {
            return deleteCascadeJdbc(tenantId, jobId, actorId, deletedAt);
        }
        return deleteCascadeInMemory(tenantId, jobId, actorId, deletedAt);
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        if (dataSource != null) {
            return listUsageByTenantJdbc(tenantId, safeLimit);
        }
        return usageLedger.stream()
                .filter(u -> tenantId.equals(u.tenantId()))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .limit(safeLimit)
                .toList();
    }

    // --- In-memory fallback implementation ---

    private synchronized CreateOcrOutcome createIdempotentInMemory(
            OcrJobRecord job, UsageLedgerRecord usageEntry) {
        String idemComposite = compositeKey(job.tenantId(), job.idempotencyKey());
        String existingId = jobIdByTenantAndIdem.get(idemComposite);
        if (existingId != null) {
            OcrJobRecord existing = jobsById.get(existingId);
            if (existing != null) {
                if (existing.payloadSha256().equals(job.payloadSha256())) {
                    return new CreateOcrOutcome(
                            withChunks(existing, chunksByJobId.getOrDefault(existingId, List.of())),
                            true);
                }
                throw new R30OcrException(
                        409,
                        CODE_IDEMPOTENCY_CONFLICT,
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
        }
        jobsById.put(job.id(), job);
        jobIdByTenantAndIdem.put(idemComposite, job.id());
        chunksByJobId.put(job.id(), List.copyOf(job.chunks()));
        usageLedger.add(usageEntry);
        return new CreateOcrOutcome(job, false);
    }

    private synchronized OcrJobRecord updateOptimisticInMemory(
            String tenantId,
            String jobId,
            long expectedVersion,
            String status,
            String languageCode,
            String extractedText,
            boolean quarantined,
            List<OcrChunkRecord> replacementChunks,
            String actorId,
            Instant updatedAt) {
        OcrJobRecord current = jobsById.get(jobId);
        if (current == null || !tenantId.equals(current.tenantId())) {
            throw new R30OcrException(404, CODE_NOT_FOUND, "OCR attachment job not found");
        }
        if (current.version() != expectedVersion) {
            throw new R30OcrException(
                    409,
                    CODE_VERSION_CONFLICT,
                    "Optimistic locking conflict: expected version "
                            + expectedVersion
                            + " but current version is "
                            + current.version());
        }
        List<OcrChunkRecord> nextChunks =
                replacementChunks != null
                        ? List.copyOf(replacementChunks)
                        : chunksByJobId.getOrDefault(jobId, List.of());
        OcrJobRecord updated =
                new OcrJobRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.filename(),
                        current.mimeType(),
                        current.sizeBytes(),
                        languageCode,
                        extractedText,
                        quarantined ? 0.0 : current.confidenceScore(),
                        current.attachmentSha256(),
                        quarantined,
                        status,
                        current.payloadSha256(),
                        current.version() + 1L,
                        current.createdBy(),
                        current.createdAt(),
                        updatedAt,
                        nextChunks);
        jobsById.put(jobId, updated);
        chunksByJobId.put(jobId, nextChunks);
        usageLedger.add(
                new UsageLedgerRecord(
                        UUID.randomUUID().toString(),
                        tenantId,
                        jobId,
                        "UPDATE",
                        updated.mimeType(),
                        updated.sizeBytes(),
                        nextChunks.size(),
                        updated.quarantined(),
                        actorId,
                        updatedAt));
        return updated;
    }

    private synchronized boolean deleteCascadeInMemory(
            String tenantId, String jobId, String actorId, Instant deletedAt) {
        OcrJobRecord current = jobsById.get(jobId);
        if (current == null || !tenantId.equals(current.tenantId())) {
            return false;
        }
        int removedChunks = chunksByJobId.getOrDefault(jobId, List.of()).size();
        jobsById.remove(jobId);
        jobIdByTenantAndIdem.remove(compositeKey(current.tenantId(), current.idempotencyKey()));
        chunksByJobId.remove(jobId);
        usageLedger.add(
                new UsageLedgerRecord(
                        UUID.randomUUID().toString(),
                        tenantId,
                        jobId,
                        "DELETE",
                        current.mimeType(),
                        current.sizeBytes(),
                        removedChunks,
                        current.quarantined(),
                        actorId,
                        deletedAt));
        return true;
    }

    // --- JDBC implementation ---

    private CreateOcrOutcome createIdempotentJdbc(OcrJobRecord job, UsageLedgerRecord usageEntry) {
        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<OcrJobRecord> existing =
                        findByTenantAndIdempotencyKeyJdbc(
                                conn, job.tenantId(), job.idempotencyKey());
                if (existing.isPresent()) {
                    conn.rollback();
                    return handleExistingIdempotent(existing.get(), job.payloadSha256());
                }

                insertJobJdbc(conn, job);
                insertChunksJdbc(conn, job.chunks());
                insertUsageJdbc(conn, usageEntry);
                conn.commit();
                return new CreateOcrOutcome(job, false);
            } catch (SQLException ex) {
                safeRollback(conn);
                if (isUniqueConstraintViolation(ex)) {
                    Optional<OcrJobRecord> concurrent =
                            findByTenantAndIdempotencyKeyJdbc(
                                    conn, job.tenantId(), job.idempotencyKey());
                    if (concurrent.isPresent()) {
                        return handleExistingIdempotent(concurrent.get(), job.payloadSha256());
                    }
                }
                throw new IllegalStateException("Failed to persist OCR attachment job", ex);
            } finally {
                restoreAutoCommit(conn, previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire JDBC connection", ex);
        }
    }

    private CreateOcrOutcome handleExistingIdempotent(
            OcrJobRecord existing, String incomingPayloadSha256) {
        if (existing.payloadSha256().equals(incomingPayloadSha256)) {
            return new CreateOcrOutcome(existing, true);
        }
        throw new R30OcrException(
                409,
                CODE_IDEMPOTENCY_CONFLICT,
                "Idempotency-Key already used with a divergent payload for this tenant");
    }

    private Optional<OcrJobRecord> findByIdJdbc(String tenantId, String jobId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, filename, mime_type, size_bytes, "
                        + "language_code, extracted_text, confidence_score, attachment_sha256, "
                        + "quarantined, status, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_ocr_attachment_jobs_f30 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                OcrJobRecord base = mapJobRow(rs);
                List<OcrChunkRecord> chunks = loadChunksJdbc(conn, tenantId, base.id());
                return Optional.of(withChunks(base, chunks));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query OCR attachment job", ex);
        }
    }

    private Optional<OcrJobRecord> findByTenantAndIdempotencyKeyJdbc(
            Connection conn, String tenantId, String idempotencyKey) throws SQLException {
        String sql =
                "SELECT id, tenant_id, idempotency_key, filename, mime_type, size_bytes, "
                        + "language_code, extracted_text, confidence_score, attachment_sha256, "
                        + "quarantined, status, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_ocr_attachment_jobs_f30 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                OcrJobRecord base = mapJobRow(rs);
                List<OcrChunkRecord> chunks = loadChunksJdbc(conn, tenantId, base.id());
                return Optional.of(withChunks(base, chunks));
            }
        }
    }

    private List<OcrJobRecord> listByTenantJdbc(String tenantId, int limit) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, filename, mime_type, size_bytes, "
                        + "language_code, extracted_text, confidence_score, attachment_sha256, "
                        + "quarantined, status, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_ocr_attachment_jobs_f30 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        List<OcrJobRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    OcrJobRecord base = mapJobRow(rs);
                    List<OcrChunkRecord> chunks = loadChunksJdbc(conn, tenantId, base.id());
                    results.add(withChunks(base, chunks));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list OCR attachment jobs", ex);
        }
    }

    private List<OcrChunkRecord> findChunksByJobIdJdbc(String tenantId, String jobId) {
        try (Connection conn = dataSource.getConnection()) {
            return loadChunksJdbc(conn, tenantId, jobId);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load OCR chunks", ex);
        }
    }

    private OcrJobRecord updateOptimisticJdbc(
            String tenantId,
            String jobId,
            long expectedVersion,
            String status,
            String languageCode,
            String extractedText,
            boolean quarantined,
            List<OcrChunkRecord> replacementChunks,
            String actorId,
            Instant updatedAt) {
        String updateSql =
                "UPDATE rj_stirling_pdf_ocr_attachment_jobs_f30 "
                        + "SET status = ?, language_code = ?, extracted_text = ?, quarantined = ?, "
                        + "confidence_score = CASE WHEN ? THEN 0.0 ELSE confidence_score END, "
                        + "version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, status);
                    ps.setString(2, languageCode);
                    ps.setString(3, extractedText);
                    ps.setBoolean(4, quarantined);
                    ps.setBoolean(5, quarantined);
                    ps.setTimestamp(6, Timestamp.from(updatedAt));
                    ps.setString(7, jobId);
                    ps.setString(8, tenantId);
                    ps.setLong(9, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }

                if (updatedRows == 0) {
                    Optional<OcrJobRecord> existing = findByIdWithinConn(conn, tenantId, jobId);
                    conn.rollback();
                    if (existing.isEmpty()) {
                        throw new R30OcrException(
                                404, CODE_NOT_FOUND, "OCR attachment job not found");
                    }
                    throw new R30OcrException(
                            409,
                            CODE_VERSION_CONFLICT,
                            "Optimistic locking conflict: expected version "
                                    + expectedVersion
                                    + " but current version is "
                                    + existing.get().version());
                }

                if (replacementChunks != null) {
                    try (PreparedStatement del =
                            conn.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_ocr_attachment_chunks_f30 WHERE job_id = ? AND tenant_id = ?")) {
                        del.setString(1, jobId);
                        del.setString(2, tenantId);
                        del.executeUpdate();
                    }
                    insertChunksJdbc(conn, replacementChunks);
                }

                OcrJobRecord refreshed =
                        findByIdWithinConn(conn, tenantId, jobId)
                                .orElseThrow(
                                        () ->
                                                new IllegalStateException(
                                                        "Updated OCR job disappeared in transaction"));

                insertUsageJdbc(
                        conn,
                        new UsageLedgerRecord(
                                UUID.randomUUID().toString(),
                                tenantId,
                                jobId,
                                "UPDATE",
                                refreshed.mimeType(),
                                refreshed.sizeBytes(),
                                refreshed.chunks().size(),
                                refreshed.quarantined(),
                                actorId,
                                updatedAt));
                conn.commit();
                return refreshed;
            } catch (R30OcrException ex) {
                throw ex;
            } catch (SQLException ex) {
                safeRollback(conn);
                throw new IllegalStateException("Failed to update OCR attachment job", ex);
            } finally {
                restoreAutoCommit(conn, previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire JDBC connection", ex);
        }
    }

    private boolean deleteCascadeJdbc(
            String tenantId, String jobId, String actorId, Instant deletedAt) {
        try (Connection conn = dataSource.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<OcrJobRecord> existing = findByIdWithinConn(conn, tenantId, jobId);
                if (existing.isEmpty()) {
                    conn.rollback();
                    return false;
                }
                OcrJobRecord job = existing.get();
                try (PreparedStatement ps =
                        conn.prepareStatement(
                                "DELETE FROM rj_stirling_pdf_ocr_attachment_jobs_f30 WHERE id = ? AND tenant_id = ?")) {
                    ps.setString(1, jobId);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }
                insertUsageJdbc(
                        conn,
                        new UsageLedgerRecord(
                                UUID.randomUUID().toString(),
                                tenantId,
                                jobId,
                                "DELETE",
                                job.mimeType(),
                                job.sizeBytes(),
                                job.chunks().size(),
                                job.quarantined(),
                                actorId,
                                deletedAt));
                conn.commit();
                return true;
            } catch (SQLException ex) {
                safeRollback(conn);
                throw new IllegalStateException("Failed to delete OCR attachment job", ex);
            } finally {
                restoreAutoCommit(conn, previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire JDBC connection", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId, int limit) {
        String sql =
                "SELECT id, tenant_id, job_id, action, mime_type, size_bytes, chunk_count, "
                        + "quarantined, actor_id, recorded_at "
                        + "FROM rj_stirling_pdf_ocr_attachment_usage_f30 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC LIMIT ?";
        List<UsageLedgerRecord> rows = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("job_id"),
                                    rs.getString("action"),
                                    rs.getString("mime_type"),
                                    rs.getLong("size_bytes"),
                                    rs.getInt("chunk_count"),
                                    rs.getBoolean("quarantined"),
                                    rs.getString("actor_id"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return rows;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list OCR usage ledger", ex);
        }
    }

    private Optional<OcrJobRecord> findByIdWithinConn(
            Connection conn, String tenantId, String jobId) throws SQLException {
        String sql =
                "SELECT id, tenant_id, idempotency_key, filename, mime_type, size_bytes, "
                        + "language_code, extracted_text, confidence_score, attachment_sha256, "
                        + "quarantined, status, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_ocr_attachment_jobs_f30 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                OcrJobRecord base = mapJobRow(rs);
                List<OcrChunkRecord> chunks = loadChunksJdbc(conn, tenantId, base.id());
                return Optional.of(withChunks(base, chunks));
            }
        }
    }

    private void insertJobJdbc(Connection conn, OcrJobRecord job) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_ocr_attachment_jobs_f30 "
                        + "(id, tenant_id, idempotency_key, filename, mime_type, size_bytes, "
                        + "language_code, extracted_text, confidence_score, attachment_sha256, "
                        + "quarantined, status, payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, job.id());
            ps.setString(2, job.tenantId());
            ps.setString(3, job.idempotencyKey());
            ps.setString(4, job.filename());
            ps.setString(5, job.mimeType());
            ps.setLong(6, job.sizeBytes());
            ps.setString(7, job.languageCode());
            ps.setString(8, job.extractedText());
            ps.setDouble(9, job.confidenceScore());
            ps.setString(10, job.attachmentSha256());
            ps.setBoolean(11, job.quarantined());
            ps.setString(12, job.status());
            ps.setString(13, job.payloadSha256());
            ps.setLong(14, job.version());
            ps.setString(15, job.createdBy());
            ps.setTimestamp(16, Timestamp.from(job.createdAt()));
            ps.setTimestamp(17, Timestamp.from(job.updatedAt()));
            ps.executeUpdate();
        }
    }

    private void insertChunksJdbc(Connection conn, List<OcrChunkRecord> chunks)
            throws SQLException {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_ocr_attachment_chunks_f30 "
                        + "(id, job_id, tenant_id, chunk_index, content, token_estimate, "
                        + "char_offset_start, char_offset_end, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (OcrChunkRecord chunk : chunks) {
                ps.setString(1, chunk.id());
                ps.setString(2, chunk.jobId());
                ps.setString(3, chunk.tenantId());
                ps.setInt(4, chunk.chunkIndex());
                ps.setString(5, chunk.content());
                ps.setInt(6, chunk.tokenEstimate());
                ps.setInt(7, chunk.charOffsetStart());
                ps.setInt(8, chunk.charOffsetEnd());
                ps.setTimestamp(9, Timestamp.from(chunk.createdAt()));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void insertUsageJdbc(Connection conn, UsageLedgerRecord entry) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_ocr_attachment_usage_f30 "
                        + "(id, tenant_id, job_id, action, mime_type, size_bytes, chunk_count, "
                        + "quarantined, actor_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.jobId());
            ps.setString(4, entry.action());
            ps.setString(5, entry.mimeType());
            ps.setLong(6, entry.sizeBytes());
            ps.setInt(7, entry.chunkCount());
            ps.setBoolean(8, entry.quarantined());
            ps.setString(9, entry.actorId());
            ps.setTimestamp(10, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        }
    }

    private List<OcrChunkRecord> loadChunksJdbc(Connection conn, String tenantId, String jobId)
            throws SQLException {
        String sql =
                "SELECT id, job_id, tenant_id, chunk_index, content, token_estimate, "
                        + "char_offset_start, char_offset_end, created_at "
                        + "FROM rj_stirling_pdf_ocr_attachment_chunks_f30 "
                        + "WHERE tenant_id = ? AND job_id = ? ORDER BY chunk_index ASC";
        List<OcrChunkRecord> chunks = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    chunks.add(
                            new OcrChunkRecord(
                                    rs.getString("id"),
                                    rs.getString("job_id"),
                                    rs.getString("tenant_id"),
                                    rs.getInt("chunk_index"),
                                    rs.getString("content"),
                                    rs.getInt("token_estimate"),
                                    rs.getInt("char_offset_start"),
                                    rs.getInt("char_offset_end"),
                                    rs.getTimestamp("created_at").toInstant()));
                }
            }
        }
        return chunks;
    }

    private static OcrJobRecord mapJobRow(ResultSet rs) throws SQLException {
        return new OcrJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("filename"),
                rs.getString("mime_type"),
                rs.getLong("size_bytes"),
                rs.getString("language_code"),
                rs.getString("extracted_text"),
                rs.getDouble("confidence_score"),
                rs.getString("attachment_sha256"),
                rs.getBoolean("quarantined"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                List.of());
    }

    private static OcrJobRecord withChunks(OcrJobRecord base, List<OcrChunkRecord> chunks) {
        return new OcrJobRecord(
                base.id(),
                base.tenantId(),
                base.idempotencyKey(),
                base.filename(),
                base.mimeType(),
                base.sizeBytes(),
                base.languageCode(),
                base.extractedText(),
                base.confidenceScore(),
                base.attachmentSha256(),
                base.quarantined(),
                base.status(),
                base.payloadSha256(),
                base.version(),
                base.createdBy(),
                base.createdAt(),
                base.updatedAt(),
                chunks);
    }

    private static String compositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        return "23505".equals(state) || "23000".equals(state);
    }

    private static void safeRollback(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Preserve original SQL failure
        }
    }

    private static void restoreAutoCommit(Connection conn, boolean previousAutoCommit) {
        try {
            conn.setAutoCommit(previousAutoCommit);
        } catch (SQLException ignored) {
            // Best-effort connection state restore
        }
    }
}
