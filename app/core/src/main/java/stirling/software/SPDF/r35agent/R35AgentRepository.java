package stirling.software.SPDF.r35agent;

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

import stirling.software.SPDF.r35agent.R35AgentModels.DomainAgentRecord;
import stirling.software.SPDF.r35agent.R35AgentModels.UsageLedgerRecord;

@Repository
public class R35AgentRepository {

    public static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String VERSION_CONFLICT = "VERSION_CONFLICT";

    private final DataSource dataSource;
    private final Map<String, DomainAgentRecord> records = new ConcurrentHashMap<>();
    private final Map<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    public R35AgentRepository() {
        this.dataSource = null;
    }

    @Autowired
    public R35AgentRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public DomainAgentRecord save(DomainAgentRecord r) {
        if (dataSource != null) {
            return saveJdbc(r);
        }
        String key = r.tenantId() + "|" + r.idempotencyKey();
        String existingId = idempotencyIndex.putIfAbsent(key, r.id());
        if (existingId != null) {
            DomainAgentRecord ex = records.get(existingId);
            if (ex != null) {
                if (!ex.payloadSha256().equals(r.payloadSha256())) {
                    throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
                }
                return ex;
            }
        }
        records.put(r.id(), r);
        return r;
    }

    public Optional<DomainAgentRecord> findByTenantAndIdempotencyKey(String tenantId, String idem) {
        if (dataSource != null) {
            return findByIdemJdbc(tenantId, idem);
        }
        String id = idempotencyIndex.get(tenantId + "|" + idem);
        return id == null ? Optional.empty() : Optional.ofNullable(records.get(id));
    }

    public Optional<DomainAgentRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        DomainAgentRecord r = records.get(id);
        return (r == null || !r.tenantId().equals(tenantId)) ? Optional.empty() : Optional.of(r);
    }

    public List<DomainAgentRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listJdbc(tenantId);
        }
        return records.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(DomainAgentRecord::createdAt).reversed())
                .toList();
    }

    public DomainAgentRecord updateOptimistic(
            String tenantId,
            String id,
            long expectedVersion,
            String status,
            double observedLatencyMs,
            double improvementPct,
            boolean degradedMode,
            Instant updatedAt) {
        if (dataSource != null) {
            return updateJdbc(
                    tenantId,
                    id,
                    expectedVersion,
                    status,
                    observedLatencyMs,
                    improvementPct,
                    degradedMode,
                    updatedAt);
        }
        DomainAgentRecord updated =
                records.computeIfPresent(
                        id,
                        (k, ex) -> {
                            if (!ex.tenantId().equals(tenantId)) {
                                return ex;
                            }
                            if (ex.version() != expectedVersion) {
                                throw new IllegalStateException(VERSION_CONFLICT);
                            }
                            return new DomainAgentRecord(
                                    ex.id(),
                                    ex.tenantId(),
                                    ex.idempotencyKey(),
                                    ex.agentName(),
                                    ex.goalPrompt(),
                                    ex.maxIterations(),
                                    ex.targetLatencyMs(),
                                    ex.baselineLatencyMs(),
                                    observedLatencyMs,
                                    improvementPct,
                                    degradedMode,
                                    status,
                                    ex.planSha256(),
                                    ex.payloadSha256(),
                                    ex.version() + 1,
                                    ex.createdBy(),
                                    ex.createdAt(),
                                    updatedAt);
                        });
        if (updated == null || !updated.tenantId().equals(tenantId)) {
            throw new IllegalArgumentException("NOT_FOUND");
        }
        return updated;
    }

    public boolean delete(String tenantId, String id) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_domain_agents_f35 WHERE id = ? AND tenant_id = ?")) {
                ps.setString(1, id);
                ps.setString(2, tenantId);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_DELETE_FAILED", e);
            }
        }
        DomainAgentRecord ex = records.get(id);
        if (ex == null || !ex.tenantId().equals(tenantId)) {
            return false;
        }
        records.remove(id);
        idempotencyIndex.remove(tenantId + "|" + ex.idempotencyKey());
        return true;
    }

    public void appendUsage(UsageLedgerRecord u) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO rj_stirling_pdf_domain_agent_usage_f35 (ledger_id, tenant_id, agent_id, action, units, actor, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, u.ledgerId());
                ps.setString(2, u.tenantId());
                ps.setString(3, u.agentId());
                ps.setString(4, u.action());
                ps.setInt(5, u.units());
                ps.setString(6, u.actor());
                ps.setTimestamp(7, Timestamp.from(u.recordedAt()));
                ps.executeUpdate();
                return;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_INSERT_FAILED", e);
            }
        }
        usageLedger.add(u);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        if (dataSource != null) {
            List<UsageLedgerRecord> out = new ArrayList<>();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT ledger_id, tenant_id, agent_id, action, units, actor, recorded_at FROM rj_stirling_pdf_domain_agent_usage_f35 WHERE tenant_id = ? ORDER BY recorded_at DESC")) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(
                                new UsageLedgerRecord(
                                        rs.getString("ledger_id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("agent_id"),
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

    private DomainAgentRecord saveJdbc(DomainAgentRecord r) {
        Optional<DomainAgentRecord> ex = findByIdemJdbc(r.tenantId(), r.idempotencyKey());
        if (ex.isPresent()) {
            if (!ex.get().payloadSha256().equals(r.payloadSha256())) {
                throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
            }
            return ex.get();
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_domain_agents_f35 (id, tenant_id, idempotency_key, agent_name, goal_prompt, max_iterations, target_latency_ms, baseline_latency_ms, observed_latency_ms, improvement_pct, degraded_mode, status, plan_sha256, payload_sha256, version, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, r.id());
            ps.setString(2, r.tenantId());
            ps.setString(3, r.idempotencyKey());
            ps.setString(4, r.agentName());
            ps.setString(5, r.goalPrompt());
            ps.setInt(6, r.maxIterations());
            ps.setDouble(7, r.targetLatencyMs());
            ps.setDouble(8, r.baselineLatencyMs());
            ps.setDouble(9, r.observedLatencyMs());
            ps.setDouble(10, r.improvementPct());
            ps.setBoolean(11, r.degradedMode());
            ps.setString(12, r.status());
            ps.setString(13, r.planSha256());
            ps.setString(14, r.payloadSha256());
            ps.setLong(15, r.version());
            ps.setString(16, r.createdBy());
            ps.setTimestamp(17, Timestamp.from(r.createdAt()));
            ps.setTimestamp(18, Timestamp.from(r.updatedAt()));
            ps.executeUpdate();
            return r;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_INSERT_FAILED", e);
        }
    }

    private Optional<DomainAgentRecord> findByIdemJdbc(String tenantId, String idem) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "SELECT * FROM rj_stirling_pdf_domain_agents_f35 WHERE tenant_id = ? AND idempotency_key = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, idem);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private Optional<DomainAgentRecord> findByIdJdbc(String tenantId, String id) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "SELECT * FROM rj_stirling_pdf_domain_agents_f35 WHERE tenant_id = ? AND id = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private List<DomainAgentRecord> listJdbc(String tenantId) {
        List<DomainAgentRecord> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "SELECT * FROM rj_stirling_pdf_domain_agents_f35 WHERE tenant_id = ? ORDER BY created_at DESC")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_LIST_FAILED", e);
        }
    }

    private DomainAgentRecord updateJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            String status,
            double observedLatencyMs,
            double improvementPct,
            boolean degradedMode,
            Instant updatedAt) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "UPDATE rj_stirling_pdf_domain_agents_f35 SET status = ?, observed_latency_ms = ?, improvement_pct = ?, degraded_mode = ?, version = version + 1, updated_at = ? WHERE id = ? AND tenant_id = ? AND version = ?")) {
            ps.setString(1, status);
            ps.setDouble(2, observedLatencyMs);
            ps.setDouble(3, improvementPct);
            ps.setBoolean(4, degradedMode);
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

    private DomainAgentRecord map(ResultSet rs) throws SQLException {
        return new DomainAgentRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("agent_name"),
                rs.getString("goal_prompt"),
                rs.getInt("max_iterations"),
                rs.getDouble("target_latency_ms"),
                rs.getDouble("baseline_latency_ms"),
                rs.getDouble("observed_latency_ms"),
                rs.getDouble("improvement_pct"),
                rs.getBoolean("degraded_mode"),
                rs.getString("status"),
                rs.getString("plan_sha256"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
