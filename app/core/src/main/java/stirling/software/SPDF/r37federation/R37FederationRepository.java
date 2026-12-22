package stirling.software.SPDF.r37federation;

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

import stirling.software.SPDF.r37federation.R37FederationModels.ApiErrorException;
import stirling.software.SPDF.r37federation.R37FederationModels.FederatedShareRecord;
import stirling.software.SPDF.r37federation.R37FederationModels.UsageEntry;
import stirling.software.SPDF.r37federation.R37FederationModels.UsageSummaryResponse;

/**
 * Strict JDBC repository for R43-F37 federated shares and immutable usage ledger.
 *
 * <p>All queries use parameterized {@link PreparedStatement} calls scoped by {@code tenant_id} with
 * zero in-memory fallback.
 */
@Repository
public class R37FederationRepository {

    private static final String SHARE_COLUMNS =
            "id, tenant_id, idempotency_key, target_org_id, dataset_slug, access_scope, "
                    + "revenue_share_bps, manifest_sha256, share_token_hmac, expires_at, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, share_id, operation, actor_id, idempotency_key, "
                    + "revenue_share_bps, http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R37FederationRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public FederatedShareRecord insert(FederatedShareRecord record) {
        String sql =
                "INSERT INTO rj_stirling_pdf_federated_shares_f37 ("
                        + SHARE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.targetOrgId());
            ps.setString(5, record.datasetSlug());
            ps.setString(6, record.accessScope());
            ps.setInt(7, record.revenueShareBps());
            ps.setString(8, record.manifestSha256());
            ps.setString(9, record.shareTokenHmac());
            ps.setTimestamp(10, Timestamp.from(record.expiresAt()));
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setInt(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert federated share", ex);
        }
    }

    public Optional<FederatedShareRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + SHARE_COLUMNS
                        + " FROM rj_stirling_pdf_federated_shares_f37 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapShare(rs));
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to find federated share by id", ex);
        }
    }

    public Optional<FederatedShareRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + SHARE_COLUMNS
                        + " FROM rj_stirling_pdf_federated_shares_f37 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapShare(rs));
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to find federated share by idempotency key", ex);
        }
    }

    public List<FederatedShareRecord> listByTenant(String tenantId, String statusFilter) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                hasStatus
                        ? "SELECT "
                                + SHARE_COLUMNS
                                + " FROM rj_stirling_pdf_federated_shares_f37 "
                                + "WHERE tenant_id = ? AND status = ? "
                                + "ORDER BY updated_at DESC, id ASC"
                        : "SELECT "
                                + SHARE_COLUMNS
                                + " FROM rj_stirling_pdf_federated_shares_f37 "
                                + "WHERE tenant_id = ? "
                                + "ORDER BY updated_at DESC, id ASC";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            if (hasStatus) {
                ps.setString(2, statusFilter.trim());
            }
            List<FederatedShareRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapShare(rs));
                }
            }
            return List.copyOf(results);
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list federated shares", ex);
        }
    }

    public Optional<FederatedShareRecord> updateWithOptimisticLock(
            String tenantId,
            String id,
            int expectedVersion,
            String accessScope,
            int revenueShareBps,
            String status,
            Instant expiresAt,
            String payloadSha256,
            String shareTokenHmac,
            Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_federated_shares_f37 "
                        + "SET access_scope = ?, revenue_share_bps = ?, status = ?, expires_at = ?, "
                        + "payload_sha256 = ?, share_token_hmac = ?, version = version + 1, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accessScope);
            ps.setInt(2, revenueShareBps);
            ps.setString(3, status);
            ps.setTimestamp(4, Timestamp.from(expiresAt));
            ps.setString(5, payloadSha256);
            ps.setString(6, shareTokenHmac);
            ps.setTimestamp(7, Timestamp.from(updatedAt));
            ps.setString(8, tenantId);
            ps.setString(9, id);
            ps.setInt(10, expectedVersion);
            int rows = ps.executeUpdate();
            if (rows == 0) {
                return Optional.empty();
            }
            return findById(tenantId, id);
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update federated share", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_federated_shares_f37 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete federated share", ex);
        }
    }

    public UsageEntry recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_federated_usage_f37 ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            if (entry.shareId() == null) {
                ps.setNull(3, Types.VARCHAR);
            } else {
                ps.setString(3, entry.shareId());
            }
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            if (entry.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, entry.idempotencyKey());
            }
            ps.setInt(7, entry.revenueShareBps());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
            return entry;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to record federated usage entry", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId) {
        String aggSql =
                "SELECT COUNT(*) AS total_events, "
                        + "COALESCE(SUM(CASE WHEN operation = 'CREATE' THEN 1 ELSE 0 END), 0) AS create_count, "
                        + "COALESCE(SUM(CASE WHEN operation = 'REPLAY' THEN 1 ELSE 0 END), 0) AS replay_count, "
                        + "COALESCE(SUM(CASE WHEN operation = 'UPDATE' THEN 1 ELSE 0 END), 0) AS update_count, "
                        + "COALESCE(SUM(CASE WHEN operation = 'DELETE' THEN 1 ELSE 0 END), 0) AS delete_count, "
                        + "COALESCE(SUM(CASE WHEN operation = 'READ' OR operation = 'LIST' THEN 1 ELSE 0 END), 0) AS read_count, "
                        + "COALESCE(SUM(revenue_share_bps), 0) AS total_bps "
                        + "FROM rj_stirling_pdf_federated_usage_f37 "
                        + "WHERE tenant_id = ?";

        String recentSql =
                "SELECT "
                        + USAGE_COLUMNS
                        + " FROM rj_stirling_pdf_federated_usage_f37 "
                        + "WHERE tenant_id = ? "
                        + "ORDER BY created_at DESC, id ASC "
                        + "FETCH FIRST 50 ROWS ONLY";

        try (Connection conn = dataSource.getConnection()) {
            long totalEvents = 0;
            long createCount = 0;
            long replayCount = 0;
            long updateCount = 0;
            long deleteCount = 0;
            long readCount = 0;
            long totalBps = 0;

            try (PreparedStatement ps = conn.prepareStatement(aggSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        totalEvents = rs.getLong("total_events");
                        createCount = rs.getLong("create_count");
                        replayCount = rs.getLong("replay_count");
                        updateCount = rs.getLong("update_count");
                        deleteCount = rs.getLong("delete_count");
                        readCount = rs.getLong("read_count");
                        totalBps = rs.getLong("total_bps");
                    }
                }
            }

            List<UsageEntry> recent = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recent.add(mapUsage(rs));
                    }
                }
            }

            return new UsageSummaryResponse(
                    tenantId,
                    totalEvents,
                    createCount,
                    replayCount,
                    updateCount,
                    deleteCount,
                    readCount,
                    totalBps,
                    List.copyOf(recent));
        } catch (SQLException ex) {
            throw translateSqlException("Failed to summarize federated usage", ex);
        }
    }

    private static FederatedShareRecord mapShare(ResultSet rs) throws SQLException {
        return new FederatedShareRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("target_org_id"),
                rs.getString("dataset_slug"),
                rs.getString("access_scope"),
                rs.getInt("revenue_share_bps"),
                rs.getString("manifest_sha256"),
                rs.getString("share_token_hmac"),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static UsageEntry mapUsage(ResultSet rs) throws SQLException {
        return new UsageEntry(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("share_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("revenue_share_bps"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static ApiErrorException translateSqlException(String context, SQLException ex) {
        String sqlState = ex.getSQLState();
        if (sqlState != null && sqlState.startsWith("23")) {
            return new ApiErrorException(
                    409, "CONFLICT", context + ": constraint violation", false);
        }
        return new ApiErrorException(
                503, "DATABASE_UNAVAILABLE", context + ": " + ex.getMessage(), true);
    }
}
