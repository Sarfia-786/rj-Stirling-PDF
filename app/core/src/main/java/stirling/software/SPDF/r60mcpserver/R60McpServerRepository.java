package stirling.software.SPDF.r60mcpserver;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r60mcpserver.R60McpServerModels.McpToolRecord;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.R60McpServerException;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.ToolStatus;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.TransportMode;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F60 MCP tools and immutable usage ledger. Uses a real injected
 * DataSource with strict tenant scoping and no in-memory fallback.
 */
@Repository
public class R60McpServerRepository {

    private static final String TABLE_TOOLS = "rj_stirling_pdf_mcp_tools_f60";
    private static final String TABLE_USAGE = "rj_stirling_pdf_mcp_tool_usage_f60";

    private static final String TOOL_COLUMNS =
            "id, tenant_id, idempotency_key, tool_name, transport_mode, max_pages_per_call, "
                    + "require_human_approval, manifest_hmac, status, payload_sha256, version, "
                    + "created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, mcp_tool_id, operation, actor_id, idempotency_key, max_pages_per_call, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R60McpServerRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public McpToolRecord insertTool(McpToolRecord tool) {
        String sql =
                "INSERT INTO "
                        + TABLE_TOOLS
                        + " ("
                        + TOOL_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tool.id());
            ps.setString(2, tool.tenantId());
            ps.setString(3, tool.idempotencyKey());
            ps.setString(4, tool.toolName());
            ps.setString(5, tool.transportMode().name());
            ps.setInt(6, tool.maxPagesPerCall());
            ps.setBoolean(7, tool.requireHumanApproval());
            ps.setString(8, tool.manifestHmac());
            ps.setString(9, tool.status().name());
            ps.setString(10, tool.payloadSha256());
            ps.setInt(11, tool.version());
            ps.setString(12, tool.createdBy());
            ps.setTimestamp(13, Timestamp.from(tool.createdAt()));
            ps.setTimestamp(14, Timestamp.from(tool.updatedAt()));
            ps.executeUpdate();
            return tool;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert MCP tool", ex);
        }
    }

    public Optional<McpToolRecord> findToolById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + TOOL_COLUMNS
                        + " FROM "
                        + TABLE_TOOLS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTool(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to read MCP tool", ex);
        }
    }

    public Optional<McpToolRecord> findToolByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + TOOL_COLUMNS
                        + " FROM "
                        + TABLE_TOOLS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTool(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query MCP tool by idempotency key", ex);
        }
    }

    public List<McpToolRecord> listTools(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + TOOL_COLUMNS
                        + " FROM "
                        + TABLE_TOOLS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<McpToolRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapTool(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list MCP tools", ex);
        }
    }

    public boolean updateToolOptimistic(McpToolRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_TOOLS
                        + " SET tool_name = ?, transport_mode = ?, max_pages_per_call = ?, "
                        + "require_human_approval = ?, manifest_hmac = ?, status = ?, "
                        + "payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.toolName());
            ps.setString(2, updated.transportMode().name());
            ps.setInt(3, updated.maxPagesPerCall());
            ps.setBoolean(4, updated.requireHumanApproval());
            ps.setString(5, updated.manifestHmac());
            ps.setString(6, updated.status().name());
            ps.setString(7, updated.payloadSha256());
            ps.setInt(8, updated.version());
            ps.setTimestamp(9, Timestamp.from(updated.updatedAt()));
            ps.setString(10, updated.id());
            ps.setString(11, updated.tenantId());
            ps.setInt(12, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update MCP tool", ex);
        }
    }

    public boolean deleteTool(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_TOOLS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete MCP tool", ex);
        }
    }

    public UsageLedgerRecord insertUsage(UsageLedgerRecord usage) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.mcpToolId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.maxPagesPerCall());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to append MCP tool usage ledger record", ex);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String mcpToolIdFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        boolean filterByTool = mcpToolIdFilter != null && !mcpToolIdFilter.isBlank();
        String sql =
                filterByTool
                        ? "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? AND mcp_tool_id = ? "
                                + "ORDER BY created_at DESC, id ASC LIMIT ?"
                        : "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? "
                                + "ORDER BY created_at DESC, id ASC LIMIT ?";
        List<UsageLedgerRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            if (filterByTool) {
                ps.setString(2, mcpToolIdFilter.trim());
                ps.setInt(3, safeLimit);
            } else {
                ps.setInt(2, safeLimit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsage(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list MCP tool usage ledger records", ex);
        }
    }

    private static McpToolRecord mapTool(ResultSet rs) throws SQLException {
        return new McpToolRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("tool_name"),
                TransportMode.valueOf(rs.getString("transport_mode")),
                rs.getInt("max_pages_per_call"),
                rs.getBoolean("require_human_approval"),
                rs.getString("manifest_hmac"),
                ToolStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static UsageLedgerRecord mapUsage(ResultSet rs) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new UsageLedgerRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("mcp_tool_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("max_pages_per_call"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R60McpServerException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R60McpServerException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R60McpServerException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
