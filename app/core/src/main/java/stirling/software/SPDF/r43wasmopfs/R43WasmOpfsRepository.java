package stirling.software.SPDF.r43wasmopfs;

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

import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UsageEntry;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UsageSummaryResponse;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.WasmOpfsPolicyRecord;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** JDBC DataSource repository for R43-F43 Browser WASM+OPFS Zero-Upload Mode. */
@Repository
public class R43WasmOpfsRepository {

    private static final String TABLE = "rj_stirling_pdf_wasm_opfs_policies_f43";
    private static final String USAGE_TABLE = "rj_stirling_pdf_wasm_opfs_usage_f43";
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R43WasmOpfsRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public WasmOpfsPolicyRecord insert(WasmOpfsPolicyRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, policy_name, wasm_module_sha256,"
                        + " opfs_quota_mb, isolation_mode, zero_upload_enforced, allowed_ops_json,"
                        + " policy_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.policyName());
            ps.setString(5, record.wasmModuleSha256());
            ps.setInt(6, record.opfsQuotaMb());
            ps.setString(7, record.isolationMode());
            ps.setBoolean(8, record.zeroUploadEnforced());
            ps.setString(9, objectMapper.writeValueAsString(record.allowedOps()));
            ps.setString(10, record.policyHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setLong(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert WASM+OPFS policy", ex);
        }
    }

    public Optional<WasmOpfsPolicyRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, policy_name, wasm_module_sha256,"
                        + " opfs_quota_mb, isolation_mode, zero_upload_enforced, allowed_ops_json,"
                        + " policy_hmac, status, payload_sha256, version, created_by,"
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
            throw new IllegalStateException("Failed to find WASM+OPFS policy", ex);
        }
    }

    public Optional<WasmOpfsPolicyRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, policy_name, wasm_module_sha256,"
                        + " opfs_quota_mb, isolation_mode, zero_upload_enforced, allowed_ops_json,"
                        + " policy_hmac, status, payload_sha256, version, created_by,"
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
                    "Failed to find WASM+OPFS policy by idempotency key", ex);
        }
    }

    public List<WasmOpfsPolicyRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, policy_name, wasm_module_sha256,"
                        + " opfs_quota_mb, isolation_mode, zero_upload_enforced, allowed_ops_json,"
                        + " policy_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ?"
                        + (hasStatus ? " AND status = ?" : "")
                        + " ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            List<WasmOpfsPolicyRecord> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapRecord(rs));
                }
            }
            return rows;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list WASM+OPFS policies", ex);
        }
    }

    public boolean updateOptimistic(WasmOpfsPolicyRecord record, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET policy_name = ?, wasm_module_sha256 = ?, opfs_quota_mb = ?,"
                        + " isolation_mode = ?, zero_upload_enforced = ?, allowed_ops_json = ?,"
                        + " policy_hmac = ?, status = ?, payload_sha256 = ?, version = ?,"
                        + " updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.policyName());
            ps.setString(2, record.wasmModuleSha256());
            ps.setInt(3, record.opfsQuotaMb());
            ps.setString(4, record.isolationMode());
            ps.setBoolean(5, record.zeroUploadEnforced());
            ps.setString(6, objectMapper.writeValueAsString(record.allowedOps()));
            ps.setString(7, record.policyHmac());
            ps.setString(8, record.status());
            ps.setString(9, record.payloadSha256());
            ps.setLong(10, record.version());
            ps.setTimestamp(11, Timestamp.from(record.updatedAt()));
            ps.setString(12, record.tenantId());
            ps.setString(13, record.id());
            ps.setLong(14, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update WASM+OPFS policy", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete WASM+OPFS policy", ex);
        }
    }

    public void appendUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, policy_id, operation, actor_id, idempotency_key,"
                        + " opfs_quota_mb, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.policyId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.opfsQuotaMb());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append WASM+OPFS usage entry", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int limit) {
        String aggSql =
                "SELECT operation, COUNT(*) AS cnt, AVG(opfs_quota_mb) AS avg_quota FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation ORDER BY operation ASC";
        String recentSql =
                "SELECT id, tenant_id, policy_id, operation, actor_id, idempotency_key,"
                        + " opfs_quota_mb, http_status, event_type, correlation_id, created_at"
                        + " FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ?";
        try (Connection conn = dataSource.getConnection()) {
            Map<String, Long> byType = new LinkedHashMap<>();
            long total = 0L;
            double weightedQuota = 0.0;
            try (PreparedStatement ps = conn.prepareStatement(aggSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String op = rs.getString("operation");
                        long cnt = rs.getLong("cnt");
                        double avg = rs.getDouble("avg_quota");
                        byType.put(op, cnt);
                        total += cnt;
                        weightedQuota += avg * cnt;
                    }
                }
            }
            List<UsageEntry> recent = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recent.add(
                                new UsageEntry(
                                        rs.getString("id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("policy_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("opfs_quota_mb"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            long averageQuotaMb = total == 0L ? 0L : Math.round(weightedQuota / total);
            return new UsageSummaryResponse(tenantId, total, byType, averageQuotaMb, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize WASM+OPFS usage", ex);
        }
    }

    private WasmOpfsPolicyRecord mapRecord(ResultSet rs) throws SQLException {
        String opsJson = rs.getString("allowed_ops_json");
        List<String> allowedOps = objectMapper.readValue(opsJson, STRING_LIST_TYPE);
        return new WasmOpfsPolicyRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("policy_name"),
                rs.getString("wasm_module_sha256"),
                rs.getInt("opfs_quota_mb"),
                rs.getString("isolation_mode"),
                rs.getBoolean("zero_upload_enforced"),
                List.copyOf(allowedOps),
                rs.getString("policy_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
