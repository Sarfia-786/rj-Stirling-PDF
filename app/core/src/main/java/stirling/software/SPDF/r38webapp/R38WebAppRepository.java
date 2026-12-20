package stirling.software.SPDF.r38webapp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r38webapp.R38WebAppModels.UsageEntry;
import stirling.software.SPDF.r38webapp.R38WebAppModels.UsageSummaryResponse;
import stirling.software.SPDF.r38webapp.R38WebAppModels.WebAppRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC repository for R43-F38 (Standalone Web Application) backed by {@code
 * rj_stirling_pdf_web_apps_f38} and {@code rj_stirling_pdf_web_app_usage_f38}. Strictly uses
 * parameterized prepared statements and tenant-scoped predicates with no in-memory fallback.
 */
@Repository
public class R38WebAppRepository {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R38WebAppRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public WebAppRecord insert(WebAppRecord record) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_web_apps_f38 (
                    id, tenant_id, idempotency_key, app_slug, custom_origin,
                    bundle_version, theme_mode, csp_policy_sha256, enabled_modules_json,
                    status, payload_sha256, version, created_by, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.appSlug());
            ps.setString(5, record.customOrigin());
            ps.setString(6, record.bundleVersion());
            ps.setString(7, record.themeMode());
            ps.setString(8, record.cspPolicySha256());
            ps.setString(9, serializeModules(record.enabledModules()));
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert web app record", ex);
        }
    }

    public Optional<WebAppRecord> findById(String tenantId, String id) {
        String sql =
                """
                SELECT id, tenant_id, idempotency_key, app_slug, custom_origin,
                       bundle_version, theme_mode, csp_policy_sha256, enabled_modules_json,
                       status, payload_sha256, version, created_by, created_at, updated_at
                FROM rj_stirling_pdf_web_apps_f38
                WHERE tenant_id = ? AND id = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapWebApp(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find web app record by id", ex);
        }
    }

    public Optional<WebAppRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                """
                SELECT id, tenant_id, idempotency_key, app_slug, custom_origin,
                       bundle_version, theme_mode, csp_policy_sha256, enabled_modules_json,
                       status, payload_sha256, version, created_by, created_at, updated_at
                FROM rj_stirling_pdf_web_apps_f38
                WHERE tenant_id = ? AND idempotency_key = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapWebApp(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find web app record by idempotency key", ex);
        }
    }

    public List<WebAppRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                hasStatus
                        ? """
                          SELECT id, tenant_id, idempotency_key, app_slug, custom_origin,
                                 bundle_version, theme_mode, csp_policy_sha256, enabled_modules_json,
                                 status, payload_sha256, version, created_by, created_at, updated_at
                          FROM rj_stirling_pdf_web_apps_f38
                          WHERE tenant_id = ? AND status = ?
                          ORDER BY updated_at DESC, id ASC
                          LIMIT ? OFFSET ?
                          """
                        : """
                          SELECT id, tenant_id, idempotency_key, app_slug, custom_origin,
                                 bundle_version, theme_mode, csp_policy_sha256, enabled_modules_json,
                                 status, payload_sha256, version, created_by, created_at, updated_at
                          FROM rj_stirling_pdf_web_apps_f38
                          WHERE tenant_id = ?
                          ORDER BY updated_at DESC, id ASC
                          LIMIT ? OFFSET ?
                          """;
        List<WebAppRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter.trim());
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapWebApp(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list web app records", ex);
        }
    }

    public Optional<WebAppRecord> updateWithOptimisticLock(
            WebAppRecord updated, long expectedVersion) {
        String sql =
                """
                UPDATE rj_stirling_pdf_web_apps_f38
                SET custom_origin = ?,
                    bundle_version = ?,
                    theme_mode = ?,
                    csp_policy_sha256 = ?,
                    enabled_modules_json = ?,
                    status = ?,
                    payload_sha256 = ?,
                    version = ?,
                    updated_at = ?
                WHERE tenant_id = ? AND id = ? AND version = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.customOrigin());
            ps.setString(2, updated.bundleVersion());
            ps.setString(3, updated.themeMode());
            ps.setString(4, updated.cspPolicySha256());
            ps.setString(5, serializeModules(updated.enabledModules()));
            ps.setString(6, updated.status());
            ps.setString(7, updated.payloadSha256());
            ps.setLong(8, updated.version());
            ps.setTimestamp(9, Timestamp.from(updated.updatedAt()));
            ps.setString(10, updated.tenantId());
            ps.setString(11, updated.id());
            ps.setLong(12, expectedVersion);
            int affected = ps.executeUpdate();
            if (affected == 0) {
                return Optional.empty();
            }
            return Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update web app record", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql =
                """
                DELETE FROM rj_stirling_pdf_web_apps_f38
                WHERE tenant_id = ? AND id = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete web app record", ex);
        }
    }

    public UsageEntry recordUsage(UsageEntry entry) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_web_app_usage_f38 (
                    id, tenant_id, web_app_id, operation, actor_id,
                    idempotency_key, http_status, event_type, correlation_id, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            if (entry.webAppId() == null) {
                ps.setNull(3, Types.VARCHAR);
            } else {
                ps.setString(3, entry.webAppId());
            }
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            if (entry.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, entry.idempotencyKey());
            }
            ps.setInt(7, entry.httpStatus());
            ps.setString(8, entry.eventType());
            ps.setString(9, entry.correlationId());
            ps.setTimestamp(10, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
            return entry;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert web app usage entry", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String totalSql =
                "SELECT COUNT(*) FROM rj_stirling_pdf_web_app_usage_f38 WHERE tenant_id = ?";
        String opSql =
                """
                SELECT operation, COUNT(*) AS cnt
                FROM rj_stirling_pdf_web_app_usage_f38
                WHERE tenant_id = ?
                GROUP BY operation
                ORDER BY operation ASC
                """;
        String statusSql =
                """
                SELECT http_status, COUNT(*) AS cnt
                FROM rj_stirling_pdf_web_app_usage_f38
                WHERE tenant_id = ?
                GROUP BY http_status
                ORDER BY http_status ASC
                """;
        String recentSql =
                """
                SELECT id, tenant_id, web_app_id, operation, actor_id,
                       idempotency_key, http_status, event_type, correlation_id, created_at
                FROM rj_stirling_pdf_web_app_usage_f38
                WHERE tenant_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """;

        try (Connection conn = dataSource.getConnection()) {
            long totalOperations = 0L;
            try (PreparedStatement ps = conn.prepareStatement(totalSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        totalOperations = rs.getLong(1);
                    }
                }
            }

            Map<String, Long> countsByOperation = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(opSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        countsByOperation.put(rs.getString("operation"), rs.getLong("cnt"));
                    }
                }
            }

            Map<String, Long> countsByStatus = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(statusSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        countsByStatus.put(
                                Integer.toString(rs.getInt("http_status")), rs.getLong("cnt"));
                    }
                }
            }

            List<UsageEntry> recentEntries = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, recentLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recentEntries.add(mapUsage(rs));
                    }
                }
            }

            return new UsageSummaryResponse(
                    tenantId, totalOperations, countsByOperation, countsByStatus, recentEntries);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize web app usage ledger", ex);
        }
    }

    private WebAppRecord mapWebApp(ResultSet rs) throws SQLException {
        return new WebAppRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("app_slug"),
                rs.getString("custom_origin"),
                rs.getString("bundle_version"),
                rs.getString("theme_mode"),
                rs.getString("csp_policy_sha256"),
                deserializeModules(rs.getString("enabled_modules_json")),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private UsageEntry mapUsage(ResultSet rs) throws SQLException {
        return new UsageEntry(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("web_app_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private String serializeModules(List<String> modules) {
        try {
            return objectMapper.writeValueAsString(modules == null ? List.of() : modules);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize enabled modules", ex);
        }
    }

    private List<String> deserializeModules(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize enabled modules", ex);
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }
}
