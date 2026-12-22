package stirling.software.SPDF.r24search;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r24search.R24HybridSearchModels.IndexDocumentOutcome;
import stirling.software.SPDF.r24search.R24HybridSearchModels.QuantizedVector;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchConflictException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchDocumentRecord;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchNotFoundException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Dual-mode repository for R43-F14 backed by real JDBC prepared statements when a {@link
 * DataSource} is available, or thread-safe in-memory storage in unit-test/no-DS mode.
 *
 * <p>Enforces strict tenant predicate pushdown on every query, tenant-scoped idempotency
 * deduplication with 409 conflict detection, optimistic locking on {@code version}, cascading
 * document/term deletion without resurrection, and an immutable append-only usage ledger.
 */
@Repository
public class R24HybridSearchRepository {

    private static final String TABLE_CHECKPOINTS = "rj_stirling_pdf_search_sync_checkpoints_f14";
    private static final String TABLE_TERMS = "rj_stirling_pdf_search_terms_f14";
    private static final String TABLE_USAGE = "rj_stirling_pdf_search_usage_f14";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    // Thread-safe in-memory storage used when DataSource is absent.
    private final ConcurrentHashMap<String, SearchDocumentRecord> documentsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, Integer>> termsByCheckpointId =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<UsageLedgerRecord>> usageByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> checkpointSeqByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> tenantLocks = new ConcurrentHashMap<>();

    @Autowired
    public R24HybridSearchRepository(
            @Autowired(required = false) DataSource dataSource,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    public IndexDocumentOutcome insertIdempotent(
            String tenantId,
            String idempotencyKey,
            String documentId,
            String title,
            String contentText,
            String contentSha256,
            QuantizedVector quantizedVector,
            List<String> tags,
            String createdBy,
            Instant now,
            Map<String, Integer> termFrequencies,
            int docLength) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");

        if (dataSource != null) {
            return insertIdempotentJdbc(
                    tenantId,
                    idempotencyKey,
                    documentId,
                    title,
                    contentText,
                    contentSha256,
                    quantizedVector,
                    tags,
                    createdBy,
                    now,
                    termFrequencies,
                    docLength);
        }

        Object lock = tenantLocks.computeIfAbsent(tenantId, k -> new Object());
        synchronized (lock) {
            String idemKey = composeIdempotencyKey(tenantId, idempotencyKey);
            String existingId = idempotencyIndex.get(idemKey);
            if (existingId != null) {
                SearchDocumentRecord existing = documentsById.get(existingId);
                if (existing != null) {
                    if (existing.contentSha256().equals(contentSha256)) {
                        return new IndexDocumentOutcome(existing, true);
                    }
                    throw new SearchConflictException(
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency-Key already used with a divergent payload for this tenant");
                }
                idempotencyIndex.remove(idemKey);
            }

            long seq =
                    checkpointSeqByTenant
                            .computeIfAbsent(tenantId, k -> new AtomicLong(0L))
                            .incrementAndGet();
            String id = "ckpt_" + UUID.randomUUID().toString().replace("-", "");
            SearchDocumentRecord created =
                    new SearchDocumentRecord(
                            id,
                            tenantId,
                            idempotencyKey,
                            documentId,
                            title,
                            contentText,
                            contentSha256,
                            quantizedVector,
                            tags,
                            1L,
                            seq,
                            createdBy,
                            now,
                            now);
            documentsById.put(id, created);
            idempotencyIndex.put(idemKey, id);
            termsByCheckpointId.put(id, Map.copyOf(termFrequencies));
            return new IndexDocumentOutcome(created, false);
        }
    }

    public Optional<SearchDocumentRecord> findById(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return Optional.empty();
        }
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        SearchDocumentRecord record = documentsById.get(id);
        if (record == null || !tenantId.equals(record.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    public List<SearchDocumentRecord> listByTenant(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        List<SearchDocumentRecord> result = new ArrayList<>();
        for (SearchDocumentRecord rec : documentsById.values()) {
            if (tenantId.equals(rec.tenantId())) {
                result.add(rec);
            }
        }
        result.sort(
                Comparator.comparingLong(SearchDocumentRecord::checkpointSeq)
                        .reversed()
                        .thenComparing(SearchDocumentRecord::id));
        return Collections.unmodifiableList(result);
    }

    public SearchDocumentRecord updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String title,
            String contentText,
            String contentSha256,
            QuantizedVector quantizedVector,
            List<String> tags,
            Instant now,
            Map<String, Integer> termFrequencies,
            int docLength) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(id, "id must not be null");

        if (dataSource != null) {
            return updateWithOptimisticLockJdbc(
                    tenantId,
                    id,
                    expectedVersion,
                    title,
                    contentText,
                    contentSha256,
                    quantizedVector,
                    tags,
                    now,
                    termFrequencies,
                    docLength);
        }

        Object lock = tenantLocks.computeIfAbsent(tenantId, k -> new Object());
        synchronized (lock) {
            SearchDocumentRecord existing = documentsById.get(id);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                throw new SearchNotFoundException(
                        "DOCUMENT_NOT_FOUND", "Indexed document not found for tenant");
            }
            if (existing.version() != expectedVersion) {
                throw new SearchConflictException(
                        "VERSION_CONFLICT",
                        "Optimistic lock failed: expected version "
                                + expectedVersion
                                + " but current version is "
                                + existing.version());
            }
            long nextSeq =
                    checkpointSeqByTenant
                            .computeIfAbsent(tenantId, k -> new AtomicLong(0L))
                            .incrementAndGet();
            SearchDocumentRecord updated =
                    new SearchDocumentRecord(
                            existing.id(),
                            existing.tenantId(),
                            existing.idempotencyKey(),
                            existing.documentId(),
                            title,
                            contentText,
                            contentSha256,
                            quantizedVector,
                            tags,
                            existing.version() + 1L,
                            nextSeq,
                            existing.createdBy(),
                            existing.createdAt(),
                            now);
            documentsById.put(id, updated);
            termsByCheckpointId.put(id, Map.copyOf(termFrequencies));
            return updated;
        }
    }

    public SearchDocumentRecord deleteCascading(String tenantId, String id) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(id, "id must not be null");

        if (dataSource != null) {
            return deleteCascadingJdbc(tenantId, id);
        }

        Object lock = tenantLocks.computeIfAbsent(tenantId, k -> new Object());
        synchronized (lock) {
            SearchDocumentRecord existing = documentsById.get(id);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                throw new SearchNotFoundException(
                        "DOCUMENT_NOT_FOUND", "Indexed document not found for tenant");
            }
            documentsById.remove(id);
            termsByCheckpointId.remove(id);
            idempotencyIndex.remove(composeIdempotencyKey(tenantId, existing.idempotencyKey()));
            return existing;
        }
    }

    public void appendUsage(UsageLedgerRecord record) {
        Objects.requireNonNull(record, "usage record must not be null");
        if (dataSource != null) {
            appendUsageJdbc(record);
            return;
        }
        usageByTenant
                .computeIfAbsent(record.tenantId(), k -> new CopyOnWriteArrayList<>())
                .add(record);
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (dataSource != null) {
            return listUsageByTenantJdbc(tenantId);
        }
        CopyOnWriteArrayList<UsageLedgerRecord> list = usageByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<UsageLedgerRecord> copy = new ArrayList<>(list);
        copy.sort(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed());
        return Collections.unmodifiableList(copy);
    }

    public Map<String, Integer> findTermsForCheckpoint(String tenantId, String checkpointId) {
        if (dataSource != null) {
            return findTermsForCheckpointJdbc(tenantId, checkpointId);
        }
        SearchDocumentRecord rec = documentsById.get(checkpointId);
        if (rec == null || !tenantId.equals(rec.tenantId())) {
            return Map.of();
        }
        return termsByCheckpointId.getOrDefault(checkpointId, Map.of());
    }

    private IndexDocumentOutcome insertIdempotentJdbc(
            String tenantId,
            String idempotencyKey,
            String documentId,
            String title,
            String contentText,
            String contentSha256,
            QuantizedVector quantizedVector,
            List<String> tags,
            String createdBy,
            Instant now,
            Map<String, Integer> termFrequencies,
            int docLength) {
        String selectExistingSql =
                "SELECT id, tenant_id, idempotency_key, document_id, title, content_text, "
                        + "content_sha256, quantized_vector_b64, vector_min, vector_max, vector_dims, "
                        + "tags_json, version, checkpoint_seq, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        String nextSeqSql =
                "SELECT COALESCE(MAX(checkpoint_seq), 0) + 1 FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ?";
        String insertCheckpointSql =
                "INSERT INTO "
                        + TABLE_CHECKPOINTS
                        + " (id, tenant_id, idempotency_key, document_id, title, content_text, "
                        + "content_sha256, quantized_vector_b64, vector_min, vector_max, vector_dims, "
                        + "tags_json, version, checkpoint_seq, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<SearchDocumentRecord> existingOpt =
                        querySingleCheckpoint(conn, selectExistingSql, tenantId, idempotencyKey);
                if (existingOpt.isPresent()) {
                    SearchDocumentRecord existing = existingOpt.get();
                    conn.commit();
                    if (existing.contentSha256().equals(contentSha256)) {
                        return new IndexDocumentOutcome(existing, true);
                    }
                    throw new SearchConflictException(
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency-Key already used with a divergent payload for this tenant");
                }

                long seq = 1L;
                try (PreparedStatement ps = conn.prepareStatement(nextSeqSql)) {
                    ps.setString(1, tenantId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            seq = rs.getLong(1);
                        }
                    }
                }

                String id = "ckpt_" + UUID.randomUUID().toString().replace("-", "");
                String tagsJson = serializeTags(tags);
                Timestamp ts = Timestamp.from(now);

                try (PreparedStatement ps = conn.prepareStatement(insertCheckpointSql)) {
                    ps.setString(1, id);
                    ps.setString(2, tenantId);
                    ps.setString(3, idempotencyKey);
                    ps.setString(4, documentId);
                    ps.setString(5, title);
                    ps.setString(6, contentText);
                    ps.setString(7, contentSha256);
                    ps.setString(8, quantizedVector.quantizedBase64());
                    ps.setDouble(9, quantizedVector.min());
                    ps.setDouble(10, quantizedVector.max());
                    ps.setInt(11, quantizedVector.dims());
                    ps.setString(12, tagsJson);
                    ps.setLong(13, 1L);
                    ps.setLong(14, seq);
                    ps.setString(15, createdBy);
                    ps.setTimestamp(16, ts);
                    ps.setTimestamp(17, ts);
                    ps.executeUpdate();
                }

                insertTermsJdbc(conn, id, tenantId, termFrequencies, docLength);
                conn.commit();

                SearchDocumentRecord created =
                        new SearchDocumentRecord(
                                id,
                                tenantId,
                                idempotencyKey,
                                documentId,
                                title,
                                contentText,
                                contentSha256,
                                quantizedVector,
                                tags,
                                1L,
                                seq,
                                createdBy,
                                now,
                                now);
                return new IndexDocumentOutcome(created, false);
            } catch (RuntimeException | SQLException ex) {
                rollbackQuietly(conn);
                throw ex;
            } finally {
                restoreAutoCommitQuietly(conn, originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to persist search checkpoint", ex);
        }
    }

    private Optional<SearchDocumentRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_id, title, content_text, "
                        + "content_sha256, quantized_vector_b64, vector_min, vector_max, vector_dims, "
                        + "tags_json, version, checkpoint_seq, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection()) {
            return querySingleCheckpoint(conn, sql, tenantId, id);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query search checkpoint by id", ex);
        }
    }

    private List<SearchDocumentRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_id, title, content_text, "
                        + "content_sha256, quantized_vector_b64, vector_min, vector_max, vector_dims, "
                        + "tags_json, version, checkpoint_seq, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ? ORDER BY checkpoint_seq DESC, id ASC";
        List<SearchDocumentRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapCheckpointRow(rs));
                }
            }
            return Collections.unmodifiableList(results);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list search checkpoints for tenant", ex);
        }
    }

    private SearchDocumentRecord updateWithOptimisticLockJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            String title,
            String contentText,
            String contentSha256,
            QuantizedVector quantizedVector,
            List<String> tags,
            Instant now,
            Map<String, Integer> termFrequencies,
            int docLength) {
        String nextSeqSql =
                "SELECT COALESCE(MAX(checkpoint_seq), 0) + 1 FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ?";
        String updateSql =
                "UPDATE "
                        + TABLE_CHECKPOINTS
                        + " SET title = ?, content_text = ?, content_sha256 = ?, "
                        + "quantized_vector_b64 = ?, vector_min = ?, vector_max = ?, vector_dims = ?, "
                        + "tags_json = ?, version = version + 1, checkpoint_seq = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        String deleteTermsSql =
                "DELETE FROM " + TABLE_TERMS + " WHERE checkpoint_id = ? AND tenant_id = ?";
        String selectSql =
                "SELECT id, tenant_id, idempotency_key, document_id, title, content_text, "
                        + "content_sha256, quantized_vector_b64, vector_min, vector_max, vector_dims, "
                        + "tags_json, version, checkpoint_seq, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ? AND id = ?";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long nextSeq = 1L;
                try (PreparedStatement ps = conn.prepareStatement(nextSeqSql)) {
                    ps.setString(1, tenantId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            nextSeq = rs.getLong(1);
                        }
                    }
                }

                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, title);
                    ps.setString(2, contentText);
                    ps.setString(3, contentSha256);
                    ps.setString(4, quantizedVector.quantizedBase64());
                    ps.setDouble(5, quantizedVector.min());
                    ps.setDouble(6, quantizedVector.max());
                    ps.setInt(7, quantizedVector.dims());
                    ps.setString(8, serializeTags(tags));
                    ps.setLong(9, nextSeq);
                    ps.setTimestamp(10, Timestamp.from(now));
                    ps.setString(11, id);
                    ps.setString(12, tenantId);
                    ps.setLong(13, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }

                if (updatedRows == 0) {
                    Optional<SearchDocumentRecord> existing =
                            querySingleCheckpoint(conn, selectSql, tenantId, id);
                    conn.rollback();
                    if (existing.isEmpty()) {
                        throw new SearchNotFoundException(
                                "DOCUMENT_NOT_FOUND", "Indexed document not found for tenant");
                    }
                    throw new SearchConflictException(
                            "VERSION_CONFLICT",
                            "Optimistic lock failed: expected version "
                                    + expectedVersion
                                    + " but current version is "
                                    + existing.get().version());
                }

                try (PreparedStatement ps = conn.prepareStatement(deleteTermsSql)) {
                    ps.setString(1, id);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }
                insertTermsJdbc(conn, id, tenantId, termFrequencies, docLength);

                SearchDocumentRecord updated =
                        querySingleCheckpoint(conn, selectSql, tenantId, id)
                                .orElseThrow(
                                        () ->
                                                new IllegalStateException(
                                                        "Updated checkpoint missing"));
                conn.commit();
                return updated;
            } catch (RuntimeException | SQLException ex) {
                rollbackQuietly(conn);
                throw ex;
            } finally {
                restoreAutoCommitQuietly(conn, originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update search checkpoint", ex);
        }
    }

    private SearchDocumentRecord deleteCascadingJdbc(String tenantId, String id) {
        String selectSql =
                "SELECT id, tenant_id, idempotency_key, document_id, title, content_text, "
                        + "content_sha256, quantized_vector_b64, vector_min, vector_max, vector_dims, "
                        + "tags_json, version, checkpoint_seq, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_CHECKPOINTS
                        + " WHERE tenant_id = ? AND id = ?";
        String deleteTermsSql =
                "DELETE FROM " + TABLE_TERMS + " WHERE checkpoint_id = ? AND tenant_id = ?";
        String deleteCheckpointSql =
                "DELETE FROM " + TABLE_CHECKPOINTS + " WHERE id = ? AND tenant_id = ?";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                SearchDocumentRecord existing =
                        querySingleCheckpoint(conn, selectSql, tenantId, id)
                                .orElseThrow(
                                        () ->
                                                new SearchNotFoundException(
                                                        "DOCUMENT_NOT_FOUND",
                                                        "Indexed document not found for tenant"));

                try (PreparedStatement ps = conn.prepareStatement(deleteTermsSql)) {
                    ps.setString(1, id);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(deleteCheckpointSql)) {
                    ps.setString(1, id);
                    ps.setString(2, tenantId);
                    ps.executeUpdate();
                }

                conn.commit();
                return existing;
            } catch (RuntimeException | SQLException ex) {
                rollbackQuietly(conn);
                throw ex;
            } finally {
                restoreAutoCommitQuietly(conn, originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete search checkpoint", ex);
        }
    }

    private void insertTermsJdbc(
            Connection conn,
            String checkpointId,
            String tenantId,
            Map<String, Integer> termFrequencies,
            int docLength)
            throws SQLException {
        if (termFrequencies == null || termFrequencies.isEmpty()) {
            return;
        }
        String sql =
                "INSERT INTO "
                        + TABLE_TERMS
                        + " (id, checkpoint_id, tenant_id, term, term_frequency, doc_length) "
                        + "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (Map.Entry<String, Integer> entry : termFrequencies.entrySet()) {
                ps.setString(1, "trm_" + UUID.randomUUID().toString().replace("-", ""));
                ps.setString(2, checkpointId);
                ps.setString(3, tenantId);
                ps.setString(4, entry.getKey());
                ps.setInt(5, entry.getValue());
                ps.setInt(6, docLength);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private Map<String, Integer> findTermsForCheckpointJdbc(String tenantId, String checkpointId) {
        String sql =
                "SELECT term, term_frequency FROM "
                        + TABLE_TERMS
                        + " WHERE tenant_id = ? AND checkpoint_id = ?";
        Map<String, Integer> result = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, checkpointId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(1), rs.getInt(2));
                }
            }
            return Collections.unmodifiableMap(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load terms for checkpoint", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, principal_id, operation, document_id, checkpoint_id, "
                        + "result_count, degraded_fallback, latency_ms, request_sha256, "
                        + "correlation_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.principalId());
            ps.setString(4, record.operation());
            ps.setString(5, record.documentId());
            ps.setString(6, record.checkpointId());
            ps.setInt(7, record.resultCount());
            ps.setBoolean(8, record.degradedFallback());
            ps.setLong(9, record.latencyMs());
            ps.setString(10, record.requestSha256());
            ps.setString(11, record.correlationId());
            ps.setTimestamp(12, Timestamp.from(record.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append usage ledger entry", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, principal_id, operation, document_id, checkpoint_id, "
                        + "result_count, degraded_fallback, latency_ms, request_sha256, "
                        + "correlation_id, recorded_at "
                        + "FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? ORDER BY recorded_at DESC";
        List<UsageLedgerRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(
                            new UsageLedgerRecord(
                                    rs.getString(1),
                                    rs.getString(2),
                                    rs.getString(3),
                                    rs.getString(4),
                                    rs.getString(5),
                                    rs.getString(6),
                                    rs.getInt(7),
                                    rs.getBoolean(8),
                                    rs.getLong(9),
                                    rs.getString(10),
                                    rs.getString(11),
                                    rs.getTimestamp(12).toInstant()));
                }
            }
            return Collections.unmodifiableList(results);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list usage ledger for tenant", ex);
        }
    }

    private Optional<SearchDocumentRecord> querySingleCheckpoint(
            Connection conn, String sql, String param1, String param2) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param1);
            ps.setString(2, param2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapCheckpointRow(rs));
            }
        }
    }

    private SearchDocumentRecord mapCheckpointRow(ResultSet rs) throws SQLException {
        QuantizedVector qv =
                new QuantizedVector(
                        rs.getString("quantized_vector_b64"),
                        rs.getDouble("vector_min"),
                        rs.getDouble("vector_max"),
                        rs.getInt("vector_dims"));
        return new SearchDocumentRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("document_id"),
                rs.getString("title"),
                rs.getString("content_text"),
                rs.getString("content_sha256"),
                qv,
                deserializeTags(rs.getString("tags_json")),
                rs.getLong("version"),
                rs.getLong("checkpoint_seq"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String serializeTags(List<String> tags) {
        try {
            return objectMapper.writeValueAsString(tags == null ? List.of() : tags);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize tags", ex);
        }
    }

    private List<String> deserializeTags(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> tags = new ArrayList<>();
            for (JsonNode child : node) {
                if (child.isString() && !child.asString().isBlank()) {
                    tags.add(child.asString());
                }
            }
            return List.copyOf(tags);
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private static String composeIdempotencyKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Preserve primary exception.
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean originalAutoCommit) {
        try {
            conn.setAutoCommit(originalAutoCommit);
        } catch (SQLException ignored) {
            // Connection closing anyway.
        }
    }
}
