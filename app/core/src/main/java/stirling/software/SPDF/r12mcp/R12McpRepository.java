package stirling.software.SPDF.r12mcp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r12mcp.R12McpModels.ApprovalAuditRecord;
import stirling.software.SPDF.r12mcp.R12McpModels.McpToolInvocationRecord;
import stirling.software.SPDF.r12mcp.R12McpModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC DataSource-backed repository for R43-F12 with tenant-scoped idempotency uniqueness,
 * optimistic locking, cascading deletes, approval audit trail, and immutable usage ledger.
 */
@Repository
public class R12McpRepository {

    public record UpsertResult(McpToolInvocationRecord record, boolean created) {}

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final Map<String, McpToolInvocationRecord> invocationsById = new ConcurrentHashMap<>();
    private final Map<String, String> idByTenantIdempotency = new ConcurrentHashMap<>();
    private final Map<String, List<ApprovalAuditRecord>> auditByInvocationId =
            new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    @Autowired
    public R12McpRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public synchronized UpsertResult insertIdempotent(
            McpToolInvocationRecord candidate, ApprovalAuditRecord initialAudit) {
        if (dataSource != null) {
            return insertIdempotentJdbc(candidate, initialAudit);
        }
        String compositeKey = candidate.tenantId() + "::" + candidate.idempotencyKey();
        String existingId = idByTenantIdempotency.get(compositeKey);
        if (existingId != null) {
            McpToolInvocationRecord existing = invocationsById.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                    throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                }
                return new UpsertResult(existing, false);
            }
        }
        invocationsById.put(candidate.id(), candidate);
        idByTenantIdempotency.put(compositeKey, candidate.id());
        auditByInvocationId
                .computeIfAbsent(candidate.id(), k -> new CopyOnWriteArrayList<>())
                .add(initialAudit);
        return new UpsertResult(candidate, true);
    }

    public Optional<McpToolInvocationRecord> findByIdAndTenant(String id, String tenantId) {
        if (dataSource != null) {
            return findByIdAndTenantJdbc(id, tenantId);
        }
        McpToolInvocationRecord rec = invocationsById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public List<McpToolInvocationRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return invocationsById.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(McpToolInvocationRecord::createdAt).reversed())
                .toList();
    }

    public synchronized Optional<McpToolInvocationRecord> updateOptimistic(
            McpToolInvocationRecord updated,
            long expectedVersion,
            ApprovalAuditRecord auditRecord) {
        if (dataSource != null) {
            return updateOptimisticJdbc(updated, expectedVersion, auditRecord);
        }
        McpToolInvocationRecord current = invocationsById.get(updated.id());
        if (current == null || !current.tenantId().equals(updated.tenantId())) {
            return Optional.empty();
        }
        if (current.version() != expectedVersion) {
            throw new IllegalStateException("VERSION_CONFLICT");
        }
        invocationsById.put(updated.id(), updated);
        auditByInvocationId
                .computeIfAbsent(updated.id(), k -> new CopyOnWriteArrayList<>())
                .add(auditRecord);
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String id, String tenantId) {
        if (dataSource != null) {
            return deleteCascadeJdbc(id, tenantId);
        }
        McpToolInvocationRecord existing = invocationsById.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        invocationsById.remove(id);
        idByTenantIdempotency.remove(tenantId + "::" + existing.idempotencyKey());
        auditByInvocationId.remove(id);
        return true;
    }

    public List<ApprovalAuditRecord> listAudit(String invocationId, String tenantId) {
        if (dataSource != null) {
            return listAuditJdbc(invocationId, tenantId);
        }
        return auditByInvocationId.getOrDefault(invocationId, List.of()).stream()
                .filter(a -> a.tenantId().equals(tenantId))
                .toList();
    }

    public void appendUsage(UsageLedgerRecord entry) {
        if (dataSource != null) {
            appendUsageJdbc(entry);
            return;
        }
        usageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId) {
        if (dataSource != null) {
            return listUsageByTenantJdbc(tenantId);
        }
        return usageLedger.stream().filter(u -> u.tenantId().equals(tenantId)).toList();
    }

    private UpsertResult insertIdempotentJdbc(
            McpToolInvocationRecord c, ApprovalAuditRecord audit) {
        String lookupSql =
                "SELECT * FROM rj_stirling_pdf_mcp_tool_invocations_f12 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(lookupSql)) {
            ps.setString(1, c.tenantId());
            ps.setString(2, c.idempotencyKey());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    McpToolInvocationRecord existing = mapInvocation(rs);
                    if (!existing.payloadSha256().equals(c.payloadSha256())) {
                        throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                    }
                    return new UpsertResult(existing, false);
                }
            }
            String insertSql =
                    "INSERT INTO rj_stirling_pdf_mcp_tool_invocations_f12 "
                            + "(id, tenant_id, idempotency_key, tool_name, schema_version, "
                            + "parameters_json, payload_sha256, capability_token_hmac, "
                            + "requires_approval, approval_status, approved_by, decision_reason, "
                            + "depends_on_json, execution_order_json, version, created_by, "
                            + "created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                ins.setString(1, c.id());
                ins.setString(2, c.tenantId());
                ins.setString(3, c.idempotencyKey());
                ins.setString(4, c.toolName());
                ins.setString(5, c.schemaVersion());
                ins.setString(6, objectMapper.writeValueAsString(c.parameters()));
                ins.setString(7, c.payloadSha256());
                ins.setString(8, c.capabilityTokenHmac());
                ins.setBoolean(9, c.requiresApproval());
                ins.setString(10, c.approvalStatus());
                ins.setString(11, c.approvedBy());
                ins.setString(12, c.decisionReason());
                ins.setString(13, "[]");
                ins.setString(14, objectMapper.writeValueAsString(c.executionOrder()));
                ins.setLong(15, c.version());
                ins.setString(16, c.createdBy());
                ins.setTimestamp(17, Timestamp.from(c.createdAt()));
                ins.setTimestamp(18, Timestamp.from(c.updatedAt()));
                ins.executeUpdate();
            }
            insertAuditJdbc(conn, audit);
            return new UpsertResult(c, true);
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error inserting R43-F12 invocation", ex);
        }
    }

    private void insertAuditJdbc(Connection conn, ApprovalAuditRecord a) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_mcp_approval_audit_f12 "
                        + "(audit_id, invocation_id, tenant_id, actor_id, from_status, "
                        + "to_status, reason, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, a.auditId());
            ps.setString(2, a.invocationId());
            ps.setString(3, a.tenantId());
            ps.setString(4, a.actorId());
            ps.setString(5, a.fromStatus());
            ps.setString(6, a.toStatus());
            ps.setString(7, a.reason());
            ps.setTimestamp(8, Timestamp.from(a.recordedAt()));
            ps.executeUpdate();
        }
    }

    private Optional<McpToolInvocationRecord> findByIdAndTenantJdbc(String id, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_mcp_tool_invocations_f12 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInvocation(rs)) : Optional.empty();
            }
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error finding R43-F12 invocation", ex);
        }
    }

    private List<McpToolInvocationRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_mcp_tool_invocations_f12 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<McpToolInvocationRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapInvocation(rs));
                }
            }
            return out;
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error listing R43-F12 invocations", ex);
        }
    }

    private Optional<McpToolInvocationRecord> updateOptimisticJdbc(
            McpToolInvocationRecord u, long expectedVersion, ApprovalAuditRecord audit) {
        if (findByIdAndTenantJdbc(u.id(), u.tenantId()).isEmpty()) {
            return Optional.empty();
        }
        String sql =
                "UPDATE rj_stirling_pdf_mcp_tool_invocations_f12 SET "
                        + "approval_status = ?, approved_by = ?, decision_reason = ?, "
                        + "version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, u.approvalStatus());
            ps.setString(2, u.approvedBy());
            ps.setString(3, u.decisionReason());
            ps.setLong(4, u.version());
            ps.setTimestamp(5, Timestamp.from(u.updatedAt()));
            ps.setString(6, u.id());
            ps.setString(7, u.tenantId());
            ps.setLong(8, expectedVersion);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("VERSION_CONFLICT");
            }
            insertAuditJdbc(conn, audit);
            return Optional.of(u);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error updating R43-F12 invocation", ex);
        }
    }

    private boolean deleteCascadeJdbc(String id, String tenantId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_mcp_tool_invocations_f12 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error deleting R43-F12 invocation", ex);
        }
    }

    private List<ApprovalAuditRecord> listAuditJdbc(String invocationId, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_mcp_approval_audit_f12 "
                        + "WHERE invocation_id = ? AND tenant_id = ? ORDER BY recorded_at ASC";
        List<ApprovalAuditRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, invocationId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new ApprovalAuditRecord(
                                    rs.getString("audit_id"),
                                    rs.getString("invocation_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("actor_id"),
                                    rs.getString("from_status"),
                                    rs.getString("to_status"),
                                    rs.getString("reason"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error reading R43-F12 audit", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_mcp_usage_f12 "
                        + "(usage_id, tenant_id, principal_id, operation, resource_id, "
                        + "server_latency_ms, status_code, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.usageId());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.principalId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.resourceId());
            ps.setLong(6, entry.serverLatencyMs());
            ps.setInt(7, entry.statusCode());
            ps.setTimestamp(8, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error appending R43-F12 usage", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_mcp_usage_f12 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at ASC";
        List<UsageLedgerRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new UsageLedgerRecord(
                                    rs.getString("usage_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("principal_id"),
                                    rs.getString("operation"),
                                    rs.getString("resource_id"),
                                    rs.getLong("server_latency_ms"),
                                    rs.getInt("status_code"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error reading R43-F12 usage ledger", ex);
        }
    }

    private McpToolInvocationRecord mapInvocation(ResultSet rs)
            throws SQLException, JacksonException {
        Map<String, Object> params = new LinkedHashMap<>();
        JsonNode pNode = objectMapper.readTree(rs.getString("parameters_json"));
        if (pNode.isObject()) {
            for (var entry : pNode.properties()) {
                params.put(entry.getKey(), entry.getValue().asString());
            }
        }
        List<String> order = new ArrayList<>();
        JsonNode oNode = objectMapper.readTree(rs.getString("execution_order_json"));
        if (oNode.isArray()) {
            for (JsonNode n : oNode) {
                order.add(n.asString());
            }
        }
        return new McpToolInvocationRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("tool_name"),
                rs.getString("schema_version"),
                Map.copyOf(params),
                rs.getString("payload_sha256"),
                rs.getString("capability_token_hmac"),
                rs.getBoolean("requires_approval"),
                rs.getString("approval_status"),
                rs.getString("approved_by"),
                rs.getString("decision_reason"),
                List.copyOf(order),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
