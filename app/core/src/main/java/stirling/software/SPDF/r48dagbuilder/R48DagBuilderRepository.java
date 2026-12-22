package stirling.software.SPDF.r48dagbuilder;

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

import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.PipelineDagRecord;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.PipelineEdge;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UsageEntry;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UsageSummaryResponse;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** JDBC DataSource repository for R43-F48 Visual PDF Pipeline DAG Builder. */
@Repository
public class R48DagBuilderRepository {

    private static final String TABLE = "rj_stirling_pdf_pipeline_dags_f48";
    private static final String USAGE_TABLE = "rj_stirling_pdf_pipeline_dag_usage_f48";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R48DagBuilderRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public PipelineDagRecord insert(PipelineDagRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, pipeline_name, execution_mode,"
                        + " max_concurrency, step_nodes_json, step_edges_json,"
                        + " topological_order_json, manifest_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.pipelineName());
            ps.setString(5, record.executionMode());
            ps.setInt(6, record.maxConcurrency());
            ps.setString(7, objectMapper.writeValueAsString(record.stepNodes()));
            ps.setString(8, objectMapper.writeValueAsString(record.stepEdges()));
            ps.setString(9, objectMapper.writeValueAsString(record.topologicalOrder()));
            ps.setString(10, record.manifestHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setLong(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert pipeline DAG", ex);
        }
    }

    public Optional<PipelineDagRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, pipeline_name, execution_mode,"
                        + " max_concurrency, step_nodes_json, step_edges_json,"
                        + " topological_order_json, manifest_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at FROM "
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
            throw new IllegalStateException("Failed to find pipeline DAG", ex);
        }
    }

    public Optional<PipelineDagRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, pipeline_name, execution_mode,"
                        + " max_concurrency, step_nodes_json, step_edges_json,"
                        + " topological_order_json, manifest_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at FROM "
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
            throw new IllegalStateException("Failed to find pipeline DAG by idempotency key", ex);
        }
    }

    public List<PipelineDagRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, pipeline_name, execution_mode,"
                        + " max_concurrency, step_nodes_json, step_edges_json,"
                        + " topological_order_json, manifest_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at FROM "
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
            List<PipelineDagRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list pipeline DAGs", ex);
        }
    }

    public Optional<PipelineDagRecord> updateWithOptimisticLock(
            PipelineDagRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET pipeline_name = ?, execution_mode = ?, max_concurrency = ?,"
                        + " step_nodes_json = ?, step_edges_json = ?, topological_order_json = ?,"
                        + " manifest_hmac = ?, status = ?, payload_sha256 = ?, version = ?,"
                        + " updated_at = ? WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.pipelineName());
            ps.setString(2, updated.executionMode());
            ps.setInt(3, updated.maxConcurrency());
            ps.setString(4, objectMapper.writeValueAsString(updated.stepNodes()));
            ps.setString(5, objectMapper.writeValueAsString(updated.stepEdges()));
            ps.setString(6, objectMapper.writeValueAsString(updated.topologicalOrder()));
            ps.setString(7, updated.manifestHmac());
            ps.setString(8, updated.status());
            ps.setString(9, updated.payloadSha256());
            ps.setLong(10, updated.version());
            ps.setTimestamp(11, Timestamp.from(updated.updatedAt()));
            ps.setString(12, updated.tenantId());
            ps.setString(13, updated.id());
            ps.setLong(14, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update pipeline DAG", ex);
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
            throw new IllegalStateException("Failed to delete pipeline DAG", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, dag_id, operation, actor_id, idempotency_key,"
                        + " step_count, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.dagId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.stepCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record pipeline DAG usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt, SUM(step_count) AS steps FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, dag_id, operation, actor_id, idempotency_key, step_count,"
                        + " http_status, event_type, correlation_id, created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long totalSteps = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
                        totalSteps += rs.getLong("steps");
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
                                        rs.getString("dag_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("step_count"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            return new UsageSummaryResponse(tenantId, total, byOp, totalSteps, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize pipeline DAG usage", ex);
        }
    }

    private PipelineDagRecord mapRecord(ResultSet rs) throws SQLException {
        return new PipelineDagRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("pipeline_name"),
                rs.getString("execution_mode"),
                rs.getInt("max_concurrency"),
                fromJsonStrings(rs.getString("step_nodes_json")),
                fromJsonEdges(rs.getString("step_edges_json")),
                fromJsonStrings(rs.getString("topological_order_json")),
                rs.getString("manifest_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private List<String> fromJsonStrings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<String>>() {});
    }

    private List<PipelineEdge> fromJsonEdges(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<PipelineEdge>>() {});
    }
}
