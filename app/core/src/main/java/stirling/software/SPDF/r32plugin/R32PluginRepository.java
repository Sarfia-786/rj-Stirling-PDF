package stirling.software.SPDF.r32plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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

import stirling.software.SPDF.r32plugin.R32PluginModels.PluginManifestRecord;
import stirling.software.SPDF.r32plugin.R32PluginModels.PluginUsageRecord;
import stirling.software.SPDF.r32plugin.R32PluginModels.UsageSummary;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC repository for R43-F32 plugin manifests and immutable usage ledger using standard {@link
 * DataSource} and {@link PreparedStatement}. Includes an in-memory fallback when no {@link
 * DataSource} bean is configured.
 */
@Repository
public class R32PluginRepository {

    private static final String DDL_MANIFESTS =
            "CREATE TABLE IF NOT EXISTS rj_stirling_pdf_plugin_manifests_f32 ("
                    + "id VARCHAR(64) PRIMARY KEY, "
                    + "tenant_id VARCHAR(128) NOT NULL, "
                    + "idempotency_key VARCHAR(128) NOT NULL, "
                    + "plugin_slug VARCHAR(128) NOT NULL, "
                    + "plugin_version VARCHAR(64) NOT NULL, "
                    + "hook_event VARCHAR(128) NOT NULL, "
                    + "permissions_json TEXT NOT NULL, "
                    + "signature_sha256 VARCHAR(64) NOT NULL, "
                    + "sandbox_memory_mb INTEGER NOT NULL, "
                    + "sandbox_timeout_ms INTEGER NOT NULL, "
                    + "enabled BOOLEAN NOT NULL DEFAULT TRUE, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "payload_sha256 VARCHAR(64) NOT NULL, "
                    + "version INTEGER NOT NULL DEFAULT 1, "
                    + "created_by VARCHAR(128) NOT NULL, "
                    + "created_at TIMESTAMP NOT NULL, "
                    + "updated_at TIMESTAMP NOT NULL, "
                    + "CONSTRAINT uq_r32_plugin_manifests_tenant_idem UNIQUE (tenant_id, idempotency_key)"
                    + ")";

    private static final String DDL_USAGE =
            "CREATE TABLE IF NOT EXISTS rj_stirling_pdf_plugin_usage_f32 ("
                    + "id VARCHAR(64) PRIMARY KEY, "
                    + "tenant_id VARCHAR(128) NOT NULL, "
                    + "manifest_id VARCHAR(64), "
                    + "operation VARCHAR(64) NOT NULL, "
                    + "actor_id VARCHAR(128) NOT NULL, "
                    + "units INTEGER NOT NULL DEFAULT 1, "
                    + "status_code INTEGER NOT NULL, "
                    + "event_type VARCHAR(160) NOT NULL, "
                    + "correlation_id VARCHAR(128) NOT NULL, "
                    + "recorded_at TIMESTAMP NOT NULL"
                    + ")";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    private final ConcurrentHashMap<String, PluginManifestRecord> memoryManifests =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<PluginUsageRecord> memoryUsage =
            new CopyOnWriteArrayList<>();

    @Autowired
    public R32PluginRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (this.dataSource != null) {
            ensureSchema();
        }
    }

    private void ensureSchema() {
        try (Connection conn = dataSource.getConnection();
                Statement st = conn.createStatement()) {
            st.execute(DDL_MANIFESTS);
            st.execute(DDL_USAGE);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to initialize R43-F32 JDBC schema", ex);
        }
    }

    public Optional<PluginManifestRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource == null) {
            return memoryManifests.values().stream()
                    .filter(
                            r ->
                                    r.tenantId().equals(tenantId)
                                            && r.idempotencyKey().equals(idempotencyKey))
                    .findFirst();
        }
        String sql =
                "SELECT id, tenant_id, idempotency_key, plugin_slug, plugin_version, hook_event, "
                        + "permissions_json, signature_sha256, sandbox_memory_mb, sandbox_timeout_ms, "
                        + "enabled, status, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_plugin_manifests_f32 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapManifest(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query manifest by idempotency key", ex);
        }
    }

    public Optional<PluginManifestRecord> findById(String tenantId, String id) {
        if (dataSource == null) {
            PluginManifestRecord rec = memoryManifests.get(id);
            if (rec != null && rec.tenantId().equals(tenantId)) {
                return Optional.of(rec);
            }
            return Optional.empty();
        }
        String sql =
                "SELECT id, tenant_id, idempotency_key, plugin_slug, plugin_version, hook_event, "
                        + "permissions_json, signature_sha256, sandbox_memory_mb, sandbox_timeout_ms, "
                        + "enabled, status, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_plugin_manifests_f32 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapManifest(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query manifest by id", ex);
        }
    }

    public List<PluginManifestRecord> listByTenant(
            String tenantId, String hookEventFilter, Boolean enabledFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        if (dataSource == null) {
            return memoryManifests.values().stream()
                    .filter(r -> r.tenantId().equals(tenantId))
                    .filter(
                            r ->
                                    hookEventFilter == null
                                            || hookEventFilter.isBlank()
                                            || r.hookEvent().equals(hookEventFilter))
                    .filter(r -> enabledFilter == null || r.enabled() == enabledFilter)
                    .sorted(Comparator.comparing(PluginManifestRecord::createdAt).reversed())
                    .limit(safeLimit)
                    .toList();
        }
        StringBuilder sql =
                new StringBuilder(
                        "SELECT id, tenant_id, idempotency_key, plugin_slug, plugin_version, hook_event, "
                                + "permissions_json, signature_sha256, sandbox_memory_mb, sandbox_timeout_ms, "
                                + "enabled, status, payload_sha256, version, created_by, created_at, updated_at "
                                + "FROM rj_stirling_pdf_plugin_manifests_f32 WHERE tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        if (hookEventFilter != null && !hookEventFilter.isBlank()) {
            sql.append(" AND hook_event = ?");
            params.add(hookEventFilter.trim());
        }
        if (enabledFilter != null) {
            sql.append(" AND enabled = ?");
            params.add(enabledFilter);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        params.add(safeLimit);

        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                Object val = params.get(i);
                int idx = i + 1;
                if (val instanceof String s) {
                    ps.setString(idx, s);
                } else if (val instanceof Boolean b) {
                    ps.setBoolean(idx, b);
                } else if (val instanceof Integer n) {
                    ps.setInt(idx, n);
                }
            }
            List<PluginManifestRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapManifest(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list manifests for tenant", ex);
        }
    }

    public PluginManifestRecord insert(PluginManifestRecord record) {
        if (dataSource == null) {
            memoryManifests.put(record.id(), record);
            return record;
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_plugin_manifests_f32 ("
                        + "id, tenant_id, idempotency_key, plugin_slug, plugin_version, hook_event, "
                        + "permissions_json, signature_sha256, sandbox_memory_mb, sandbox_timeout_ms, "
                        + "enabled, status, payload_sha256, version, created_by, created_at, updated_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.pluginSlug());
            ps.setString(5, record.pluginVersion());
            ps.setString(6, record.hookEvent());
            ps.setString(7, writePermissionsJson(record.permissions()));
            ps.setString(8, record.signatureSha256());
            ps.setInt(9, record.sandboxMemoryMb());
            ps.setInt(10, record.sandboxTimeoutMs());
            ps.setBoolean(11, record.enabled());
            ps.setString(12, record.status());
            ps.setString(13, record.payloadSha256());
            ps.setInt(14, record.version());
            ps.setString(15, record.createdBy());
            ps.setTimestamp(16, Timestamp.from(record.createdAt()));
            ps.setTimestamp(17, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert plugin manifest", ex);
        }
    }

    public Optional<PluginManifestRecord> updateWithOptimisticLock(
            PluginManifestRecord updated, int expectedVersion) {
        if (dataSource == null) {
            PluginManifestRecord result =
                    memoryManifests.computeIfPresent(
                            updated.id(),
                            (k, existing) -> {
                                if (!existing.tenantId().equals(updated.tenantId())
                                        || existing.version() != expectedVersion) {
                                    return existing;
                                }
                                return updated;
                            });
            if (result != null && result.version() == updated.version()) {
                return Optional.of(result);
            }
            return Optional.empty();
        }
        String sql =
                "UPDATE rj_stirling_pdf_plugin_manifests_f32 SET "
                        + "plugin_version = ?, hook_event = ?, permissions_json = ?, signature_sha256 = ?, "
                        + "sandbox_memory_mb = ?, sandbox_timeout_ms = ?, enabled = ?, status = ?, "
                        + "payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.pluginVersion());
            ps.setString(2, updated.hookEvent());
            ps.setString(3, writePermissionsJson(updated.permissions()));
            ps.setString(4, updated.signatureSha256());
            ps.setInt(5, updated.sandboxMemoryMb());
            ps.setInt(6, updated.sandboxTimeoutMs());
            ps.setBoolean(7, updated.enabled());
            ps.setString(8, updated.status());
            ps.setString(9, updated.payloadSha256());
            ps.setInt(10, updated.version());
            ps.setTimestamp(11, Timestamp.from(updated.updatedAt()));
            ps.setString(12, updated.id());
            ps.setString(13, updated.tenantId());
            ps.setInt(14, expectedVersion);
            int affected = ps.executeUpdate();
            return affected > 0 ? Optional.of(updated) : Optional.empty();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update plugin manifest", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        if (dataSource == null) {
            PluginManifestRecord existing = memoryManifests.get(id);
            if (existing != null && existing.tenantId().equals(tenantId)) {
                return memoryManifests.remove(id, existing);
            }
            return false;
        }
        String sql =
                "DELETE FROM rj_stirling_pdf_plugin_manifests_f32 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete plugin manifest", ex);
        }
    }

    public void appendUsage(PluginUsageRecord usage) {
        if (dataSource == null) {
            memoryUsage.add(usage);
            return;
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_plugin_usage_f32 ("
                        + "id, tenant_id, manifest_id, operation, actor_id, units, status_code, "
                        + "event_type, correlation_id, recorded_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.manifestId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            ps.setInt(6, usage.units());
            ps.setInt(7, usage.statusCode());
            ps.setString(8, usage.eventType());
            ps.setString(9, usage.correlationId());
            ps.setTimestamp(10, Timestamp.from(usage.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append plugin usage record", ex);
        }
    }

    public UsageSummary summarizeUsage(String tenantId, int recentLimit) {
        int safeLimit = Math.max(1, Math.min(recentLimit, 100));
        if (dataSource == null) {
            List<PluginUsageRecord> tenantRecords =
                    memoryUsage.stream()
                            .filter(u -> u.tenantId().equals(tenantId))
                            .sorted(Comparator.comparing(PluginUsageRecord::recordedAt).reversed())
                            .toList();
            long totalEvents = tenantRecords.size();
            long totalUnits = tenantRecords.stream().mapToLong(PluginUsageRecord::units).sum();
            Map<String, Long> byOp = new LinkedHashMap<>();
            for (PluginUsageRecord r : tenantRecords) {
                byOp.merge(r.operation(), 1L, Long::sum);
            }
            List<PluginUsageRecord> recent = tenantRecords.stream().limit(safeLimit).toList();
            return new UsageSummary(tenantId, totalEvents, totalUnits, byOp, recent);
        }

        long totalEvents = 0L;
        long totalUnits = 0L;
        Map<String, Long> byOp = new LinkedHashMap<>();
        List<PluginUsageRecord> recent = new ArrayList<>();

        String aggSql =
                "SELECT operation, COUNT(*) AS cnt, COALESCE(SUM(units), 0) AS total_units "
                        + "FROM rj_stirling_pdf_plugin_usage_f32 "
                        + "WHERE tenant_id = ? GROUP BY operation ORDER BY operation";
        String recentSql =
                "SELECT id, tenant_id, manifest_id, operation, actor_id, units, status_code, "
                        + "event_type, correlation_id, recorded_at "
                        + "FROM rj_stirling_pdf_plugin_usage_f32 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC LIMIT ?";

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(aggSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String op = rs.getString("operation");
                        long cnt = rs.getLong("cnt");
                        long units = rs.getLong("total_units");
                        byOp.put(op, cnt);
                        totalEvents += cnt;
                        totalUnits += units;
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, safeLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recent.add(
                                new PluginUsageRecord(
                                        rs.getString("id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("manifest_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getInt("units"),
                                        rs.getInt("status_code"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("recorded_at").toInstant()));
                    }
                }
            }
            return new UsageSummary(tenantId, totalEvents, totalUnits, byOp, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize plugin usage ledger", ex);
        }
    }

    private PluginManifestRecord mapManifest(ResultSet rs) throws SQLException {
        return new PluginManifestRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("plugin_slug"),
                rs.getString("plugin_version"),
                rs.getString("hook_event"),
                readPermissionsJson(rs.getString("permissions_json")),
                rs.getString("signature_sha256"),
                rs.getInt("sandbox_memory_mb"),
                rs.getInt("sandbox_timeout_ms"),
                rs.getBoolean("enabled"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String writePermissionsJson(List<String> permissions) {
        try {
            return objectMapper.writeValueAsString(permissions);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize permissions JSON", ex);
        }
    }

    private List<String> readPermissionsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            List<String> perms = new ArrayList<>();
            if (node.isArray()) {
                for (JsonNode item : node) {
                    if (item.isString() && !item.asString().isBlank()) {
                        perms.add(item.asString());
                    }
                }
            }
            return List.copyOf(perms);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to parse permissions JSON", ex);
        }
    }
}
