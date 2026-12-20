package stirling.software.SPDF.r40integration;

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

import stirling.software.SPDF.r40integration.R40IntegrationModels.ModuleEdge;
import stirling.software.SPDF.r40integration.R40IntegrationModels.PlatformIntegrationRecord;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UsageEntry;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UsageSummaryResponse;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** JDBC DataSource repository for R43-F40 Final Platform Integration. */
@Repository
public class R40IntegrationRepository {

    private static final String TABLE = "rj_stirling_pdf_platform_integrations_f40";
    private static final String USAGE_TABLE = "rj_stirling_pdf_platform_integration_usage_f40";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R40IntegrationRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public PlatformIntegrationRecord insert(PlatformIntegrationRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, manifest_name, rollout_stage,"
                        + " health_quorum_pct, module_nodes_json, module_edges_json,"
                        + " attestation_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.manifestName());
            ps.setString(5, record.rolloutStage());
            ps.setInt(6, record.healthQuorumPct());
            ps.setString(7, objectMapper.writeValueAsString(record.moduleNodes()));
            ps.setString(8, objectMapper.writeValueAsString(record.moduleEdges()));
            ps.setString(9, record.attestationHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert platform integration manifest", ex);
        }
    }

    public Optional<PlatformIntegrationRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, manifest_name, rollout_stage,"
                        + " health_quorum_pct, module_nodes_json, module_edges_json,"
                        + " attestation_hmac, status, payload_sha256, version, created_by,"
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
            throw new IllegalStateException("Failed to find platform integration manifest", ex);
        }
    }

    public Optional<PlatformIntegrationRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, manifest_name, rollout_stage,"
                        + " health_quorum_pct, module_nodes_json, module_edges_json,"
                        + " attestation_hmac, status, payload_sha256, version, created_by,"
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
            throw new IllegalStateException(
                    "Failed to find platform integration manifest by idempotency key", ex);
        }
    }

    public List<PlatformIntegrationRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, manifest_name, rollout_stage,"
                        + " health_quorum_pct, module_nodes_json, module_edges_json,"
                        + " attestation_hmac, status, payload_sha256, version, created_by,"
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
            List<PlatformIntegrationRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list platform integration manifests", ex);
        }
    }

    public Optional<PlatformIntegrationRecord> updateWithOptimisticLock(
            PlatformIntegrationRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET manifest_name = ?, rollout_stage = ?, health_quorum_pct = ?,"
                        + " module_nodes_json = ?, module_edges_json = ?, attestation_hmac = ?,"
                        + " status = ?, payload_sha256 = ?, version = ?, updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.manifestName());
            ps.setString(2, updated.rolloutStage());
            ps.setInt(3, updated.healthQuorumPct());
            ps.setString(4, objectMapper.writeValueAsString(updated.moduleNodes()));
            ps.setString(5, objectMapper.writeValueAsString(updated.moduleEdges()));
            ps.setString(6, updated.attestationHmac());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setLong(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setLong(13, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update platform integration manifest", ex);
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
            throw new IllegalStateException("Failed to delete platform integration manifest", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, integration_id, operation, actor_id, idempotency_key,"
                        + " health_quorum_pct, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.integrationId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.healthQuorumPct());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record platform integration usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt, AVG(health_quorum_pct) AS avg_q FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, integration_id, operation, actor_id, idempotency_key,"
                        + " health_quorum_pct, http_status, event_type, correlation_id, created_at"
                        + " FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long weightedQ = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String op = rs.getString("operation");
                        long cnt = rs.getLong("cnt");
                        double avg = rs.getDouble("avg_q");
                        byOp.put(op, cnt);
                        total += cnt;
                        weightedQ += Math.round(avg * cnt);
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
                                        rs.getString("integration_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("health_quorum_pct"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            long avgQuorum = total == 0 ? 0L : Math.round((double) weightedQ / total);
            return new UsageSummaryResponse(tenantId, total, byOp, avgQuorum, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize platform integration usage", ex);
        }
    }

    private PlatformIntegrationRecord mapRecord(ResultSet rs) throws SQLException {
        return new PlatformIntegrationRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("manifest_name"),
                rs.getString("rollout_stage"),
                rs.getInt("health_quorum_pct"),
                fromJsonNodes(rs.getString("module_nodes_json")),
                fromJsonEdges(rs.getString("module_edges_json")),
                rs.getString("attestation_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private List<String> fromJsonNodes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<String>>() {});
    }

    private List<ModuleEdge> fromJsonEdges(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<ModuleEdge>>() {});
    }
}
