package stirling.software.SPDF.r15cisuite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiQualitySnapshotRecord;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiStageNode;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.ConflictException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.NotFoundException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Persistence repository for Feature R43-F15 backed by JDBC {@link DataSource} when available, with
 * thread-safe {@link ConcurrentHashMap} fallback storage for unit-test / no-DataSource execution.
 */
@Repository
public class R15CiSuiteRepository {

    private static final String SQL_INSERT_SNAPSHOT =
            """
            INSERT INTO rj_stirling_pdf_ci_quality_snapshots_f15 (
                id, tenant_id, idempotency_key, request_hash, suite_name, commit_sha,
                p95_latency_ms, p99_latency_ms, p95_budget_ms, p99_budget_ms,
                passed_tests, failed_tests, skipped_tests, fixture_sha256,
                stage_order_json, gate_status, version, created_by, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_INSERT_STAGE_EDGE =
            """
            INSERT INTO rj_stirling_pdf_ci_stage_edges_f15 (
                id, snapshot_id, tenant_id, stage_name, depends_on_stage, execution_rank, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_SELECT_BY_ID =
            """
            SELECT id, tenant_id, idempotency_key, request_hash, suite_name, commit_sha,
                   p95_latency_ms, p99_latency_ms, p95_budget_ms, p99_budget_ms,
                   passed_tests, failed_tests, skipped_tests, fixture_sha256,
                   stage_order_json, gate_status, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_ci_quality_snapshots_f15
            WHERE id = ? AND tenant_id = ?
            """;

    private static final String SQL_SELECT_BY_IDEM =
            """
            SELECT id, tenant_id, idempotency_key, request_hash, suite_name, commit_sha,
                   p95_latency_ms, p99_latency_ms, p95_budget_ms, p99_budget_ms,
                   passed_tests, failed_tests, skipped_tests, fixture_sha256,
                   stage_order_json, gate_status, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_ci_quality_snapshots_f15
            WHERE tenant_id = ? AND idempotency_key = ?
            """;

    private static final String SQL_LIST_BY_TENANT =
            """
            SELECT id, tenant_id, idempotency_key, request_hash, suite_name, commit_sha,
                   p95_latency_ms, p99_latency_ms, p95_budget_ms, p99_budget_ms,
                   passed_tests, failed_tests, skipped_tests, fixture_sha256,
                   stage_order_json, gate_status, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_ci_quality_snapshots_f15
            WHERE tenant_id = ?
            ORDER BY created_at DESC, id DESC
            """;

    private static final String SQL_SELECT_EDGES_BY_SNAPSHOT =
            """
            SELECT stage_name, depends_on_stage, execution_rank
            FROM rj_stirling_pdf_ci_stage_edges_f15
            WHERE snapshot_id = ? AND tenant_id = ?
            ORDER BY execution_rank ASC, stage_name ASC, depends_on_stage ASC
            """;

    private static final String SQL_UPDATE_OPTIMISTIC =
            """
            UPDATE rj_stirling_pdf_ci_quality_snapshots_f15
            SET commit_sha = ?,
                p95_latency_ms = ?,
                p99_latency_ms = ?,
                p95_budget_ms = ?,
                p99_budget_ms = ?,
                passed_tests = ?,
                failed_tests = ?,
                skipped_tests = ?,
                fixture_sha256 = ?,
                stage_order_json = ?,
                gate_status = ?,
                version = version + 1,
                updated_at = ?
            WHERE id = ? AND tenant_id = ? AND version = ?
            """;

    private static final String SQL_DELETE_EDGES =
            "DELETE FROM rj_stirling_pdf_ci_stage_edges_f15 WHERE snapshot_id = ? AND tenant_id = ?";

    private static final String SQL_DELETE_SNAPSHOT =
            "DELETE FROM rj_stirling_pdf_ci_quality_snapshots_f15 WHERE id = ? AND tenant_id = ?";

    private static final String SQL_INSERT_USAGE =
            """
            INSERT INTO rj_stirling_pdf_ci_usage_f15 (
                id, tenant_id, principal_id, operation, snapshot_id,
                gate_status, latency_ms, http_status, correlation_id, recorded_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_LIST_USAGE_BY_TENANT =
            """
            SELECT id, tenant_id, principal_id, operation, snapshot_id,
                   gate_status, latency_ms, http_status, correlation_id, recorded_at
            FROM rj_stirling_pdf_ci_usage_f15
            WHERE tenant_id = ?
            ORDER BY recorded_at DESC, id DESC
            """;

    private record StageEdgeRow(String stageName, String dependsOnStage, int executionRank) {}

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    // Thread-safe in-memory storage used when no DataSource is configured (e.g., unit tests).
    private final ConcurrentHashMap<String, CiQualitySnapshotRecord> snapshotsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantAndIdemKey =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<StageEdgeRow>> stageEdgesBySnapshotId =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<UsageLedgerRecord>> usageByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> tenantLocks = new ConcurrentHashMap<>();

    @Autowired
    public R15CiSuiteRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public R15CiSuiteRepository(ObjectMapper objectMapper) {
        this(null, objectMapper);
    }

    public CiQualitySnapshotRecord insertSnapshot(CiQualitySnapshotRecord record) {
        if (dataSource != null) {
            return insertSnapshotJdbc(record);
        }
        Object lock = tenantLocks.computeIfAbsent(record.tenantId(), k -> new Object());
        synchronized (lock) {
            String idemComposite = compositeIdemKey(record.tenantId(), record.idempotencyKey());
            String existingId = idByTenantAndIdemKey.get(idemComposite);
            if (existingId != null) {
                CiQualitySnapshotRecord existing = snapshotsById.get(existingId);
                if (existing != null) {
                    if (existing.requestHash().equals(record.requestHash())) {
                        return existing;
                    }
                    throw new ConflictException(
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency-Key already exists for this tenant with a different payload");
                }
            }
            snapshotsById.put(record.id(), record);
            idByTenantAndIdemKey.put(idemComposite, record.id());
            stageEdgesBySnapshotId.put(record.id(), buildEdgeRows(record));
            return record;
        }
    }

    public Optional<CiQualitySnapshotRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        CiQualitySnapshotRecord rec = snapshotsById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public Optional<CiQualitySnapshotRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            return findByTenantAndIdemJdbc(tenantId, idempotencyKey);
        }
        String id = idByTenantAndIdemKey.get(compositeIdemKey(tenantId, idempotencyKey));
        if (id == null) {
            return Optional.empty();
        }
        CiQualitySnapshotRecord rec = snapshotsById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public List<CiQualitySnapshotRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return snapshotsById.values().stream()
                .filter(rec -> rec.tenantId().equals(tenantId))
                .sorted(
                        Comparator.comparing(CiQualitySnapshotRecord::createdAt)
                                .reversed()
                                .thenComparing(
                                        CiQualitySnapshotRecord::id, Comparator.reverseOrder()))
                .toList();
    }

    public CiQualitySnapshotRecord updateSnapshotOptimistic(
            CiQualitySnapshotRecord updated, long expectedVersion) {
        if (dataSource != null) {
            return updateSnapshotOptimisticJdbc(updated, expectedVersion);
        }
        Object lock = tenantLocks.computeIfAbsent(updated.tenantId(), k -> new Object());
        synchronized (lock) {
            CiQualitySnapshotRecord existing = snapshotsById.get(updated.id());
            if (existing == null || !existing.tenantId().equals(updated.tenantId())) {
                throw new NotFoundException("CI snapshot not found: " + updated.id());
            }
            if (existing.version() != expectedVersion) {
                throw new ConflictException(
                        "VERSION_CONFLICT",
                        "Expected version "
                                + expectedVersion
                                + " does not match current version "
                                + existing.version());
            }
            CiQualitySnapshotRecord persisted =
                    new CiQualitySnapshotRecord(
                            existing.id(),
                            existing.tenantId(),
                            existing.idempotencyKey(),
                            existing.requestHash(),
                            existing.suiteName(),
                            updated.commitSha(),
                            updated.p95LatencyMs(),
                            updated.p99LatencyMs(),
                            updated.p95BudgetMs(),
                            updated.p99BudgetMs(),
                            updated.passedTests(),
                            updated.failedTests(),
                            updated.skippedTests(),
                            updated.fixtureSha256(),
                            updated.stageOrder(),
                            updated.stages(),
                            updated.gateStatus(),
                            updated.violations(),
                            updated.circuitBreakerOpen(),
                            existing.version() + 1L,
                            existing.createdBy(),
                            existing.createdAt(),
                            updated.updatedAt());
            snapshotsById.put(persisted.id(), persisted);
            stageEdgesBySnapshotId.put(persisted.id(), buildEdgeRows(persisted));
            return persisted;
        }
    }

    public boolean deleteSnapshot(String tenantId, String id) {
        if (dataSource != null) {
            return deleteSnapshotJdbc(tenantId, id);
        }
        Object lock = tenantLocks.computeIfAbsent(tenantId, k -> new Object());
        synchronized (lock) {
            CiQualitySnapshotRecord existing = snapshotsById.get(id);
            if (existing == null || !existing.tenantId().equals(tenantId)) {
                return false;
            }
            snapshotsById.remove(id);
            stageEdgesBySnapshotId.remove(id);
            idByTenantAndIdemKey.remove(compositeIdemKey(tenantId, existing.idempotencyKey()));
            return true;
        }
    }

    public void appendUsage(UsageLedgerRecord usage) {
        if (dataSource != null) {
            appendUsageJdbc(usage);
            return;
        }
        usageByTenant
                .computeIfAbsent(usage.tenantId(), k -> new CopyOnWriteArrayList<>())
                .add(usage);
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId) {
        if (dataSource != null) {
            return listUsageByTenantJdbc(tenantId);
        }
        List<UsageLedgerRecord> list =
                usageByTenant.getOrDefault(tenantId, new CopyOnWriteArrayList<>());
        return list.stream()
                .sorted(
                        Comparator.comparing(UsageLedgerRecord::recordedAt)
                                .reversed()
                                .thenComparing(UsageLedgerRecord::id, Comparator.reverseOrder()))
                .toList();
    }

    int countStageEdgesInMemory(String snapshotId) {
        List<StageEdgeRow> edges = stageEdgesBySnapshotId.get(snapshotId);
        return edges == null ? 0 : edges.size();
    }

    private CiQualitySnapshotRecord insertSnapshotJdbc(CiQualitySnapshotRecord record) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_SNAPSHOT)) {
                    ps.setString(1, record.id());
                    ps.setString(2, record.tenantId());
                    ps.setString(3, record.idempotencyKey());
                    ps.setString(4, record.requestHash());
                    ps.setString(5, record.suiteName());
                    ps.setString(6, record.commitSha());
                    ps.setLong(7, record.p95LatencyMs());
                    ps.setLong(8, record.p99LatencyMs());
                    ps.setLong(9, record.p95BudgetMs());
                    ps.setLong(10, record.p99BudgetMs());
                    ps.setInt(11, record.passedTests());
                    ps.setInt(12, record.failedTests());
                    ps.setInt(13, record.skippedTests());
                    ps.setString(14, record.fixtureSha256());
                    ps.setString(15, serializeStageOrder(record.stageOrder()));
                    ps.setString(16, record.gateStatus());
                    ps.setLong(17, record.version());
                    ps.setString(18, record.createdBy());
                    ps.setTimestamp(19, Timestamp.from(record.createdAt()));
                    ps.setTimestamp(20, Timestamp.from(record.updatedAt()));
                    ps.executeUpdate();
                }
                insertStageEdgesJdbc(conn, record);
                conn.commit();
                return record;
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    Optional<CiQualitySnapshotRecord> existingOpt =
                            findByTenantAndIdemJdbc(record.tenantId(), record.idempotencyKey());
                    if (existingOpt.isPresent()) {
                        CiQualitySnapshotRecord existing = existingOpt.get();
                        if (existing.requestHash().equals(record.requestHash())) {
                            return existing;
                        }
                        throw new ConflictException(
                                "IDEMPOTENCY_CONFLICT",
                                "Idempotency-Key already exists for this tenant with a different payload");
                    }
                }
                throw new IllegalStateException("Failed to insert CI quality snapshot", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Database connection failed during snapshot insert", ex);
        }
    }

    private Optional<CiQualitySnapshotRecord> findByIdJdbc(String tenantId, String id) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_SELECT_BY_ID)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                List<CiStageNode> stages = loadStageNodesJdbc(conn, id, tenantId);
                return Optional.of(mapSnapshotRow(rs, stages));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query CI quality snapshot by id", ex);
        }
    }

    private Optional<CiQualitySnapshotRecord> findByTenantAndIdemJdbc(
            String tenantId, String idempotencyKey) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_SELECT_BY_IDEM)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String snapshotId = rs.getString("id");
                List<CiStageNode> stages = loadStageNodesJdbc(conn, snapshotId, tenantId);
                return Optional.of(mapSnapshotRow(rs, stages));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to query CI quality snapshot by idempotency key", ex);
        }
    }

    private List<CiQualitySnapshotRecord> listByTenantJdbc(String tenantId) {
        List<CiQualitySnapshotRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_LIST_BY_TENANT)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String snapshotId = rs.getString("id");
                    List<CiStageNode> stages = loadStageNodesJdbc(conn, snapshotId, tenantId);
                    results.add(mapSnapshotRow(rs, stages));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list CI quality snapshots", ex);
        }
    }

    private CiQualitySnapshotRecord updateSnapshotOptimisticJdbc(
            CiQualitySnapshotRecord updated, long expectedVersion) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement(SQL_UPDATE_OPTIMISTIC)) {
                    ps.setString(1, updated.commitSha());
                    ps.setLong(2, updated.p95LatencyMs());
                    ps.setLong(3, updated.p99LatencyMs());
                    ps.setLong(4, updated.p95BudgetMs());
                    ps.setLong(5, updated.p99BudgetMs());
                    ps.setInt(6, updated.passedTests());
                    ps.setInt(7, updated.failedTests());
                    ps.setInt(8, updated.skippedTests());
                    ps.setString(9, updated.fixtureSha256());
                    ps.setString(10, serializeStageOrder(updated.stageOrder()));
                    ps.setString(11, updated.gateStatus());
                    ps.setTimestamp(12, Timestamp.from(updated.updatedAt()));
                    ps.setString(13, updated.id());
                    ps.setString(14, updated.tenantId());
                    ps.setLong(15, expectedVersion);
                    rows = ps.executeUpdate();
                }
                if (rows == 0) {
                    conn.rollback();
                    Optional<CiQualitySnapshotRecord> current =
                            findByIdJdbc(updated.tenantId(), updated.id());
                    if (current.isEmpty()) {
                        throw new NotFoundException("CI snapshot not found: " + updated.id());
                    }
                    throw new ConflictException(
                            "VERSION_CONFLICT",
                            "Expected version "
                                    + expectedVersion
                                    + " does not match current version "
                                    + current.get().version());
                }
                try (PreparedStatement delEdges = conn.prepareStatement(SQL_DELETE_EDGES)) {
                    delEdges.setString(1, updated.id());
                    delEdges.setString(2, updated.tenantId());
                    delEdges.executeUpdate();
                }
                insertStageEdgesJdbc(conn, updated);
                conn.commit();
                return new CiQualitySnapshotRecord(
                        updated.id(),
                        updated.tenantId(),
                        updated.idempotencyKey(),
                        updated.requestHash(),
                        updated.suiteName(),
                        updated.commitSha(),
                        updated.p95LatencyMs(),
                        updated.p99LatencyMs(),
                        updated.p95BudgetMs(),
                        updated.p99BudgetMs(),
                        updated.passedTests(),
                        updated.failedTests(),
                        updated.skippedTests(),
                        updated.fixtureSha256(),
                        updated.stageOrder(),
                        updated.stages(),
                        updated.gateStatus(),
                        updated.violations(),
                        updated.circuitBreakerOpen(),
                        expectedVersion + 1L,
                        updated.createdBy(),
                        updated.createdAt(),
                        updated.updatedAt());
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to update CI quality snapshot", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Database connection failed during snapshot update", ex);
        }
    }

    private boolean deleteSnapshotJdbc(String tenantId, String id) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_DELETE_SNAPSHOT)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete CI quality snapshot", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord usage) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_INSERT_USAGE)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.principalId());
            ps.setString(4, usage.operation());
            if (usage.snapshotId() == null) {
                ps.setNull(5, Types.VARCHAR);
            } else {
                ps.setString(5, usage.snapshotId());
            }
            if (usage.gateStatus() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.gateStatus());
            }
            ps.setLong(7, usage.latencyMs());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.correlationId());
            ps.setTimestamp(10, Timestamp.from(usage.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append CI usage ledger record", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        List<UsageLedgerRecord> records = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_LIST_USAGE_BY_TENANT)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp recordedTs = rs.getTimestamp("recorded_at");
                    records.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("principal_id"),
                                    rs.getString("operation"),
                                    rs.getString("snapshot_id"),
                                    rs.getString("gate_status"),
                                    rs.getLong("latency_ms"),
                                    rs.getInt("http_status"),
                                    rs.getString("correlation_id"),
                                    recordedTs == null ? Instant.EPOCH : recordedTs.toInstant()));
                }
            }
            return records;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list CI usage ledger records", ex);
        }
    }

    private void insertStageEdgesJdbc(Connection conn, CiQualitySnapshotRecord record)
            throws SQLException {
        List<StageEdgeRow> rows = buildEdgeRows(record);
        try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_STAGE_EDGE)) {
            Timestamp nowTs = Timestamp.from(record.updatedAt());
            for (StageEdgeRow row : rows) {
                ps.setString(1, UUID.randomUUID().toString());
                ps.setString(2, record.id());
                ps.setString(3, record.tenantId());
                ps.setString(4, row.stageName());
                if (row.dependsOnStage() == null) {
                    ps.setNull(5, Types.VARCHAR);
                } else {
                    ps.setString(5, row.dependsOnStage());
                }
                ps.setInt(6, row.executionRank());
                ps.setTimestamp(7, nowTs);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private List<CiStageNode> loadStageNodesJdbc(
            Connection conn, String snapshotId, String tenantId) throws SQLException {
        Map<String, List<String>> depsByStage = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_SELECT_EDGES_BY_SNAPSHOT)) {
            ps.setString(1, snapshotId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String stageName = rs.getString("stage_name");
                    String dep = rs.getString("depends_on_stage");
                    List<String> deps =
                            depsByStage.computeIfAbsent(stageName, k -> new ArrayList<>());
                    if (dep != null && !dep.isBlank()) {
                        deps.add(dep);
                    }
                }
            }
        }
        List<CiStageNode> nodes = new ArrayList<>(depsByStage.size());
        for (Map.Entry<String, List<String>> entry : depsByStage.entrySet()) {
            nodes.add(new CiStageNode(entry.getKey(), entry.getValue()));
        }
        return nodes;
    }

    private CiQualitySnapshotRecord mapSnapshotRow(ResultSet rs, List<CiStageNode> stages)
            throws SQLException {
        List<String> stageOrder = deserializeStageOrder(rs.getString("stage_order_json"));
        long p95 = rs.getLong("p95_latency_ms");
        long p99 = rs.getLong("p99_latency_ms");
        long p95Budget = rs.getLong("p95_budget_ms");
        long p99Budget = rs.getLong("p99_budget_ms");
        int failed = rs.getInt("failed_tests");
        int skipped = rs.getInt("skipped_tests");
        List<String> violations =
                R15CiSuiteService.computeBudgetViolations(
                        p95, p99, p95Budget, p99Budget, failed, skipped);
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        return new CiQualitySnapshotRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("request_hash"),
                rs.getString("suite_name"),
                rs.getString("commit_sha"),
                p95,
                p99,
                p95Budget,
                p99Budget,
                rs.getInt("passed_tests"),
                failed,
                skipped,
                rs.getString("fixture_sha256"),
                stageOrder,
                stages,
                rs.getString("gate_status"),
                violations,
                false,
                rs.getLong("version"),
                rs.getString("created_by"),
                createdTs == null ? Instant.EPOCH : createdTs.toInstant(),
                updatedTs == null ? Instant.EPOCH : updatedTs.toInstant());
    }

    private List<StageEdgeRow> buildEdgeRows(CiQualitySnapshotRecord record) {
        Map<String, Integer> rankByStage = new LinkedHashMap<>();
        List<String> order = record.stageOrder();
        for (int i = 0; i < order.size(); i++) {
            rankByStage.put(order.get(i), i);
        }
        List<StageEdgeRow> rows = new ArrayList<>();
        for (CiStageNode node : record.stages()) {
            int rank = rankByStage.getOrDefault(node.name(), 0);
            if (node.dependsOn().isEmpty()) {
                rows.add(new StageEdgeRow(node.name(), null, rank));
            } else {
                for (String dep : node.dependsOn()) {
                    rows.add(new StageEdgeRow(node.name(), dep, rank));
                }
            }
        }
        return rows;
    }

    private String serializeStageOrder(List<String> stageOrder) {
        try {
            return objectMapper.writeValueAsString(stageOrder);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize stage order", ex);
        }
    }

    private List<String> deserializeStageOrder(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode tree = objectMapper.readTree(json);
            if (!tree.isArray()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (JsonNode n : tree) {
                if (n.isString()) {
                    out.add(n.asString());
                }
            }
            return List.copyOf(out);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize stage order", ex);
        }
    }

    private static String compositeIdemKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String sqlState = ex.getSQLState();
        return sqlState != null && sqlState.startsWith("23");
    }
}
