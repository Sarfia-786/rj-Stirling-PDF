package stirling.software.SPDF.r34pwa;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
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

import stirling.software.SPDF.r34pwa.R34PwaModels.PwaSubscriptionRecord;
import stirling.software.SPDF.r34pwa.R34PwaModels.UsageLedgerEntry;
import stirling.software.SPDF.r34pwa.R34PwaModels.UsageSummaryResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Pure JDBC repository for R43-F34 PWA subscriptions and immutable usage ledger. Uses parameterized
 * prepared statements and enforces tenant scoping on every query.
 */
@Repository
public class R34PwaRepository {

    private static final String SUB_COLUMNS =
            "id, tenant_id, idempotency_key, device_id, endpoint_url, vapid_key_sha256, "
                    + "cache_strategy, offline_quota_mb, alert_channels_json, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R34PwaRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public Optional<PwaSubscriptionRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + SUB_COLUMNS
                        + " FROM rj_stirling_pdf_pwa_subscriptions_f34 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSubscription(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to query PWA subscription by idempotency key", ex);
        }
    }

    public Optional<PwaSubscriptionRecord> findByTenantAndId(String tenantId, String id) {
        String sql =
                "SELECT "
                        + SUB_COLUMNS
                        + " FROM rj_stirling_pdf_pwa_subscriptions_f34 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSubscription(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query PWA subscription by id", ex);
        }
    }

    public List<PwaSubscriptionRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT "
                        + SUB_COLUMNS
                        + " FROM rj_stirling_pdf_pwa_subscriptions_f34 "
                        + "WHERE tenant_id = ?"
                        + (hasStatus ? " AND status = ?" : "")
                        + " ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?";
        List<PwaSubscriptionRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapSubscription(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list PWA subscriptions", ex);
        }
    }

    public PwaSubscriptionRecord insert(PwaSubscriptionRecord record) {
        String sql =
                "INSERT INTO rj_stirling_pdf_pwa_subscriptions_f34 ("
                        + SUB_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.deviceId());
            ps.setString(5, record.endpointUrl());
            ps.setString(6, record.vapidKeySha256());
            ps.setString(7, record.cacheStrategy());
            ps.setInt(8, record.offlineQuotaMb());
            ps.setString(9, serializeChannels(record.alertChannels()));
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert PWA subscription", ex);
        }
    }

    public Optional<PwaSubscriptionRecord> updateOptimistic(
            String tenantId,
            String id,
            long expectedVersion,
            String endpointUrl,
            String vapidKeySha256,
            String cacheStrategy,
            int offlineQuotaMb,
            List<String> alertChannels,
            String status,
            String payloadSha256,
            Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_pwa_subscriptions_f34 "
                        + "SET endpoint_url = ?, vapid_key_sha256 = ?, cache_strategy = ?, "
                        + "offline_quota_mb = ?, alert_channels_json = ?, status = ?, "
                        + "payload_sha256 = ?, version = version + 1, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, endpointUrl);
            ps.setString(2, vapidKeySha256);
            ps.setString(3, cacheStrategy);
            ps.setInt(4, offlineQuotaMb);
            ps.setString(5, serializeChannels(alertChannels));
            ps.setString(6, status);
            ps.setString(7, payloadSha256);
            ps.setTimestamp(8, Timestamp.from(updatedAt));
            ps.setString(9, tenantId);
            ps.setString(10, id);
            ps.setLong(11, expectedVersion);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update PWA subscription", ex);
        }
        return findByTenantAndId(tenantId, id);
    }

    public boolean deleteByTenantAndId(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_pwa_subscriptions_f34 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete PWA subscription", ex);
        }
    }

    public void appendUsageLedger(UsageLedgerEntry entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_pwa_usage_f34 "
                        + "(id, tenant_id, subscription_id, operation, actor_id, idempotency_key, "
                        + "offline_quota_mb, http_status, event_type, correlation_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.subscriptionId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.offlineQuotaMb());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append PWA usage ledger entry", ex);
        }
    }

    public UsageSummaryResponse getUsageSummary(String tenantId, int recentLimit) {
        long totalSubscriptions = 0L;
        long activeSubscriptions = 0L;
        long totalOfflineQuotaMb = 0L;
        long totalOperations = 0L;
        Map<String, Long> operationsByType = new LinkedHashMap<>();
        List<UsageLedgerEntry> recentLedger = new ArrayList<>();

        String subAggSql =
                "SELECT COUNT(*) AS total_cnt, "
                        + "SUM(CASE WHEN status = 'ACTIVE' THEN 1 ELSE 0 END) AS active_cnt, "
                        + "COALESCE(SUM(offline_quota_mb), 0) AS quota_sum "
                        + "FROM rj_stirling_pdf_pwa_subscriptions_f34 WHERE tenant_id = ?";

        String opAggSql =
                "SELECT operation, COUNT(*) AS op_cnt "
                        + "FROM rj_stirling_pdf_pwa_usage_f34 WHERE tenant_id = ? "
                        + "GROUP BY operation ORDER BY operation ASC";

        String recentSql =
                "SELECT id, tenant_id, subscription_id, operation, actor_id, idempotency_key, "
                        + "offline_quota_mb, http_status, event_type, correlation_id, created_at "
                        + "FROM rj_stirling_pdf_pwa_usage_f34 WHERE tenant_id = ? "
                        + "ORDER BY created_at DESC, id DESC LIMIT ?";

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(subAggSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        totalSubscriptions = rs.getLong("total_cnt");
                        activeSubscriptions = rs.getLong("active_cnt");
                        totalOfflineQuotaMb = rs.getLong("quota_sum");
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(opAggSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String op = rs.getString("operation");
                        long cnt = rs.getLong("op_cnt");
                        operationsByType.put(op, cnt);
                        totalOperations += cnt;
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, recentLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recentLedger.add(
                                new UsageLedgerEntry(
                                        rs.getString("id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("subscription_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("offline_quota_mb"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to compute PWA usage summary", ex);
        }

        return new UsageSummaryResponse(
                tenantId,
                totalSubscriptions,
                activeSubscriptions,
                totalOfflineQuotaMb,
                totalOperations,
                operationsByType,
                recentLedger,
                Instant.now());
    }

    private PwaSubscriptionRecord mapSubscription(ResultSet rs) throws SQLException {
        return new PwaSubscriptionRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("device_id"),
                rs.getString("endpoint_url"),
                rs.getString("vapid_key_sha256"),
                rs.getString("cache_strategy"),
                rs.getInt("offline_quota_mb"),
                deserializeChannels(rs.getString("alert_channels_json")),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String serializeChannels(List<String> channels) {
        try {
            return objectMapper.writeValueAsString(channels == null ? List.of() : channels);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize alert_channels_json", ex);
        }
    }

    private List<String> deserializeChannels(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> channels = new ArrayList<>();
            for (JsonNode item : node) {
                if (item.isString() && !item.asString().isBlank()) {
                    channels.add(item.asString());
                }
            }
            return List.copyOf(channels);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize alert_channels_json", ex);
        }
    }
}
