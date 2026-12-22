package stirling.software.SPDF.r28lightrag;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r28lightrag.R28LightRagModels.GraphEdge;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.LightRagContextRecord;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Repository
public class R28LightRagRepository {

    public static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String VERSION_CONFLICT = "VERSION_CONFLICT";

    private final DataSource dataSource;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, LightRagContextRecord> contexts = new ConcurrentHashMap<>();
    private final Map<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    public R28LightRagRepository() {
        this.dataSource = null;
    }

    @Autowired
    public R28LightRagRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public LightRagContextRecord save(LightRagContextRecord record) {
        if (dataSource != null) {
            return saveJdbc(record);
        }
        String key = record.tenantId() + "|" + record.idempotencyKey();
        String existingId = idempotencyIndex.putIfAbsent(key, record.id());
        if (existingId != null) {
            LightRagContextRecord existing = contexts.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(record.payloadSha256())) {
                    throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
                }
                return existing;
            }
        }
        contexts.put(record.id(), record);
        return record;
    }

    public Optional<LightRagContextRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            return findByIdempotencyKeyJdbc(tenantId, idempotencyKey);
        }
        String id = idempotencyIndex.get(tenantId + "|" + idempotencyKey);
        return id == null ? Optional.empty() : Optional.ofNullable(contexts.get(id));
    }

    public Optional<LightRagContextRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        LightRagContextRecord r = contexts.get(id);
        return (r == null || !r.tenantId().equals(tenantId)) ? Optional.empty() : Optional.of(r);
    }

    public List<LightRagContextRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return contexts.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(LightRagContextRecord::createdAt).reversed())
                .toList();
    }

    public LightRagContextRecord updateOptimistic(
            String tenantId,
            String id,
            long expectedVersion,
            int maxHops,
            String status,
            List<String> reachableNodes,
            String subgraphSha256,
            Instant updatedAt) {
        if (dataSource != null) {
            return updateJdbc(
                    tenantId,
                    id,
                    expectedVersion,
                    maxHops,
                    status,
                    reachableNodes,
                    subgraphSha256,
                    updatedAt);
        }
        LightRagContextRecord updated =
                contexts.computeIfPresent(
                        id,
                        (k, existing) -> {
                            if (!existing.tenantId().equals(tenantId)) {
                                return existing;
                            }
                            if (existing.version() != expectedVersion) {
                                throw new IllegalStateException(VERSION_CONFLICT);
                            }
                            return new LightRagContextRecord(
                                    existing.id(),
                                    existing.tenantId(),
                                    existing.idempotencyKey(),
                                    existing.graphName(),
                                    existing.entitySeed(),
                                    maxHops,
                                    existing.contextQuery(),
                                    existing.edges(),
                                    subgraphSha256,
                                    reachableNodes,
                                    status,
                                    existing.degradedMode(),
                                    existing.payloadSha256(),
                                    existing.version() + 1,
                                    existing.createdBy(),
                                    existing.createdAt(),
                                    updatedAt);
                        });
        if (updated == null || !updated.tenantId().equals(tenantId)) {
            throw new IllegalArgumentException("NOT_FOUND");
        }
        return updated;
    }

    public boolean delete(String tenantId, String id) {
        if (dataSource != null) {
            return deleteJdbc(tenantId, id);
        }
        LightRagContextRecord existing = contexts.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        contexts.remove(id);
        idempotencyIndex.remove(tenantId + "|" + existing.idempotencyKey());
        return true;
    }

    public void appendUsage(UsageLedgerRecord entry) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO rj_stirling_pdf_lightrag_usage_f28 (ledger_id, tenant_id, context_id, action, units, actor, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, entry.ledgerId());
                ps.setString(2, entry.tenantId());
                ps.setString(3, entry.contextId());
                ps.setString(4, entry.action());
                ps.setInt(5, entry.units());
                ps.setString(6, entry.actor());
                ps.setTimestamp(7, Timestamp.from(entry.recordedAt()));
                ps.executeUpdate();
                return;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_INSERT_FAILED", e);
            }
        }
        usageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        if (dataSource != null) {
            List<UsageLedgerRecord> out = new ArrayList<>();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT ledger_id, tenant_id, context_id, action, units, actor, recorded_at FROM rj_stirling_pdf_lightrag_usage_f28 WHERE tenant_id = ? ORDER BY recorded_at DESC")) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(
                                new UsageLedgerRecord(
                                        rs.getString("ledger_id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("context_id"),
                                        rs.getString("action"),
                                        rs.getInt("units"),
                                        rs.getString("actor"),
                                        rs.getTimestamp("recorded_at").toInstant()));
                    }
                }
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_QUERY_FAILED", e);
            }
        }
        return usageLedger.stream()
                .filter(u -> u.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    private String toJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (JacksonException e) {
            throw new IllegalStateException("JSON_SERIALIZE_FAILED", e);
        }
    }

    private List<GraphEdge> readEdges(String json) {
        try {
            return mapper.readValue(json, new TypeReference<List<GraphEdge>>() {});
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private List<String> readStrings(String json) {
        try {
            return mapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private LightRagContextRecord saveJdbc(LightRagContextRecord r) {
        Optional<LightRagContextRecord> existing =
                findByIdempotencyKeyJdbc(r.tenantId(), r.idempotencyKey());
        if (existing.isPresent()) {
            if (!existing.get().payloadSha256().equals(r.payloadSha256())) {
                throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
            }
            return existing.get();
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_lightrag_contexts_f28 "
                        + "(id, tenant_id, idempotency_key, graph_name, entity_seed, max_hops, context_query, edges_json, "
                        + "subgraph_sha256, reachable_nodes_json, status, degraded_mode, payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, r.id());
            ps.setString(2, r.tenantId());
            ps.setString(3, r.idempotencyKey());
            ps.setString(4, r.graphName());
            ps.setString(5, r.entitySeed());
            ps.setInt(6, r.maxHops());
            ps.setString(7, r.contextQuery());
            ps.setString(8, toJson(r.edges()));
            ps.setString(9, r.subgraphSha256());
            ps.setString(10, toJson(r.reachableNodes()));
            ps.setString(11, r.status());
            ps.setBoolean(12, r.degradedMode());
            ps.setString(13, r.payloadSha256());
            ps.setLong(14, r.version());
            ps.setString(15, r.createdBy());
            ps.setTimestamp(16, Timestamp.from(r.createdAt()));
            ps.setTimestamp(17, Timestamp.from(r.updatedAt()));
            ps.executeUpdate();
            return r;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_INSERT_FAILED", e);
        }
    }

    private Optional<LightRagContextRecord> findByIdempotencyKeyJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_lightrag_contexts_f28 WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private Optional<LightRagContextRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_lightrag_contexts_f28 WHERE tenant_id = ? AND id = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private List<LightRagContextRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_lightrag_contexts_f28 WHERE tenant_id = ? ORDER BY created_at DESC";
        List<LightRagContextRecord> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRow(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_LIST_FAILED", e);
        }
    }

    private LightRagContextRecord updateJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            int maxHops,
            String status,
            List<String> reachableNodes,
            String subgraphSha256,
            Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_lightrag_contexts_f28 SET max_hops = ?, status = ?, reachable_nodes_json = ?, "
                        + "subgraph_sha256 = ?, version = version + 1, updated_at = ? WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, maxHops);
            ps.setString(2, status);
            ps.setString(3, toJson(reachableNodes));
            ps.setString(4, subgraphSha256);
            ps.setTimestamp(5, Timestamp.from(updatedAt));
            ps.setString(6, id);
            ps.setString(7, tenantId);
            ps.setLong(8, expectedVersion);
            if (ps.executeUpdate() == 0) {
                if (findByIdJdbc(tenantId, id).isEmpty()) {
                    throw new IllegalArgumentException("NOT_FOUND");
                }
                throw new IllegalStateException(VERSION_CONFLICT);
            }
            return findByIdJdbc(tenantId, id).orElseThrow();
        } catch (SQLException e) {
            throw new IllegalStateException("DB_UPDATE_FAILED", e);
        }
    }

    private boolean deleteJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_lightrag_contexts_f28 WHERE id = ? AND tenant_id = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_DELETE_FAILED", e);
        }
    }

    private LightRagContextRecord mapRow(ResultSet rs) throws SQLException {
        return new LightRagContextRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("graph_name"),
                rs.getString("entity_seed"),
                rs.getInt("max_hops"),
                rs.getString("context_query"),
                readEdges(rs.getString("edges_json")),
                rs.getString("subgraph_sha256"),
                readStrings(rs.getString("reachable_nodes_json")),
                rs.getString("status"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
