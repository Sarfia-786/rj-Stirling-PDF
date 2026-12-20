package stirling.software.SPDF.r36georep;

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

import stirling.software.SPDF.r36georep.R36GeoRepModels.DagEdge;
import stirling.software.SPDF.r36georep.R36GeoRepModels.GeoReplicationRecord;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UsageEntry;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UsageSummaryResponse;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** JDBC DataSource repository for R43-F36 Active-Active Multi-Region Geo-Replication. */
@Repository
public class R36GeoRepRepository {

    private static final String TABLE = "rj_stirling_pdf_geo_replications_f36";
    private static final String USAGE_TABLE = "rj_stirling_pdf_geo_replication_usage_f36";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R36GeoRepRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public GeoReplicationRecord insert(GeoReplicationRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, topology_name, primary_region,"
                        + " replica_regions_json, dag_edges_json, conflict_resolution,"
                        + " rpo_seconds, checkpoint_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.topologyName());
            ps.setString(5, record.primaryRegion());
            ps.setString(6, toJson(record.replicaRegions()));
            ps.setString(7, toJson(record.dagEdges()));
            ps.setString(8, record.conflictResolution());
            ps.setInt(9, record.rpoSeconds());
            ps.setString(10, record.checkpointHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setLong(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert geo-replication topology", ex);
        }
    }

    public Optional<GeoReplicationRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, topology_name, primary_region,"
                        + " replica_regions_json, dag_edges_json, conflict_resolution,"
                        + " rpo_seconds, checkpoint_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRecord(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find geo-replication topology by id", ex);
        }
    }

    public Optional<GeoReplicationRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, topology_name, primary_region,"
                        + " replica_regions_json, dag_edges_json, conflict_resolution,"
                        + " rpo_seconds, checkpoint_hmac, status, payload_sha256, version,"
                        + " created_by, created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRecord(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to find geo-replication topology by idempotency key", ex);
        }
    }

    public List<GeoReplicationRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, topology_name, primary_region,"
                        + " replica_regions_json, dag_edges_json, conflict_resolution,"
                        + " rpo_seconds, checkpoint_hmac, status, payload_sha256, version,"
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
            List<GeoReplicationRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapRecord(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list geo-replication topologies", ex);
        }
    }

    public Optional<GeoReplicationRecord> updateWithOptimisticLock(
            GeoReplicationRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET topology_name = ?, replica_regions_json = ?, dag_edges_json = ?,"
                        + " conflict_resolution = ?, rpo_seconds = ?, checkpoint_hmac = ?,"
                        + " status = ?, payload_sha256 = ?, version = ?, updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.topologyName());
            ps.setString(2, toJson(updated.replicaRegions()));
            ps.setString(3, toJson(updated.dagEdges()));
            ps.setString(4, updated.conflictResolution());
            ps.setInt(5, updated.rpoSeconds());
            ps.setString(6, updated.checkpointHmac());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setLong(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setLong(13, expectedVersion);
            int affected = ps.executeUpdate();
            if (affected == 0) {
                return Optional.empty();
            }
            return Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update geo-replication topology", ex);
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
            throw new IllegalStateException("Failed to delete geo-replication topology", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, replication_id, operation, actor_id, idempotency_key,"
                        + " rpo_seconds, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.replicationId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.rpoSeconds());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record geo-replication usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt, AVG(rpo_seconds) AS avg_rpo FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, replication_id, operation, actor_id, idempotency_key,"
                        + " rpo_seconds, http_status, event_type, correlation_id, created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long rpoSumWeighted = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String op = rs.getString("operation");
                        long cnt = rs.getLong("cnt");
                        double avg = rs.getDouble("avg_rpo");
                        byOp.put(op, cnt);
                        total += cnt;
                        rpoSumWeighted += Math.round(avg * cnt);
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
                                        rs.getString("replication_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("rpo_seconds"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            long avgRpo = total == 0 ? 0L : Math.round((double) rpoSumWeighted / total);
            return new UsageSummaryResponse(tenantId, total, byOp, avgRpo, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize geo-replication usage", ex);
        }
    }

    private GeoReplicationRecord mapRecord(ResultSet rs) throws SQLException {
        return new GeoReplicationRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("topology_name"),
                rs.getString("primary_region"),
                fromJsonList(rs.getString("replica_regions_json")),
                fromJsonEdges(rs.getString("dag_edges_json")),
                rs.getString("conflict_resolution"),
                rs.getInt("rpo_seconds"),
                rs.getString("checkpoint_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<String>>() {});
    }

    private List<DagEdge> fromJsonEdges(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<DagEdge>>() {});
    }
}
