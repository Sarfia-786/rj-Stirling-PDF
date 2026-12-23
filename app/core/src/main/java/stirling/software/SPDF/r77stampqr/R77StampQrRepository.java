package stirling.software.SPDF.r77stampqr;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r77stampqr.R77StampQrModels.ApiErrorException;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.StampQrAssetRecord;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UsageEventRecord;

/** Real JDBC repository backed strictly by {@link DataSource} for R43-F77. */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R77StampQrRepository {

    private static final String TABLE_ASSETS = "rj_stirling_pdf_stamp_qr_library_f77";
    private static final String TABLE_USAGE = "rj_stirling_pdf_stamp_qr_usage_f77";

    private static final String ASSET_COLUMNS =
            "id, tenant_id, idempotency_key, asset_name, asset_type, payload_template, "
                    + "opacity_percent, include_timestamp, seal_hmac, status, payload_sha256, "
                    + "version, created_by, created_at, updated_at";

    private final DataSource dataSource;

    @Autowired
    public R77StampQrRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_77__create_rj_stirling_pdf_stamp_qr_library_f77.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public Optional<StampQrAssetRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + ASSET_COLUMNS
                        + " FROM "
                        + TABLE_ASSETS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAsset(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw dbError("Failed to query stamp/QR asset by idempotency key", ex);
        }
    }

    public Optional<StampQrAssetRecord> findByTenantAndId(String tenantId, String id) {
        String sql =
                "SELECT "
                        + ASSET_COLUMNS
                        + " FROM "
                        + TABLE_ASSETS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAsset(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw dbError("Failed to fetch stamp/QR asset", ex);
        }
    }

    public List<StampQrAssetRecord> listByTenant(
            String tenantId, String statusFilter, String assetTypeFilter, int limit, int offset) {
        StringBuilder sql =
                new StringBuilder("SELECT ")
                        .append(ASSET_COLUMNS)
                        .append(" FROM ")
                        .append(TABLE_ASSETS)
                        .append(" WHERE tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);

        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND status = ?");
            params.add(statusFilter);
        }
        if (assetTypeFilter != null && !assetTypeFilter.isBlank()) {
            sql.append(" AND asset_type = ?");
            params.add(assetTypeFilter);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);

        List<StampQrAssetRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapAsset(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw dbError("Failed to list stamp/QR assets", ex);
        }
    }

    public void insertAsset(StampQrAssetRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_ASSETS
                        + " ("
                        + ASSET_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.assetName());
            ps.setString(5, record.assetType());
            ps.setString(6, record.payloadTemplate());
            ps.setInt(7, record.opacityPercent());
            ps.setBoolean(8, record.includeTimestamp());
            ps.setString(9, record.sealHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw dbError("Failed to insert stamp/QR asset", ex);
        }
    }

    public boolean updateAssetWithOptimisticLock(StampQrAssetRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_ASSETS
                        + " SET asset_name = ?, payload_template = ?, opacity_percent = ?, "
                        + "include_timestamp = ?, seal_hmac = ?, status = ?, payload_sha256 = ?, "
                        + "version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.assetName());
            ps.setString(2, updated.payloadTemplate());
            ps.setInt(3, updated.opacityPercent());
            ps.setBoolean(4, updated.includeTimestamp());
            ps.setString(5, updated.sealHmac());
            ps.setString(6, updated.status());
            ps.setString(7, updated.payloadSha256());
            ps.setLong(8, updated.version());
            ps.setTimestamp(9, Timestamp.from(updated.updatedAt()));
            ps.setString(10, updated.tenantId());
            ps.setString(11, updated.id());
            ps.setLong(12, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw dbError("Failed to update stamp/QR asset", ex);
        }
    }

    public boolean deleteByTenantAndId(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_ASSETS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw dbError("Failed to delete stamp/QR asset", ex);
        }
    }

    public void insertUsageEvent(UsageEventRecord event) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, asset_id, operation, actor_id, idempotency_key, "
                        + "opacity_percent, http_status, event_type, correlation_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.id());
            ps.setString(2, event.tenantId());
            ps.setString(3, event.assetId());
            ps.setString(4, event.operation());
            ps.setString(5, event.actorId());
            ps.setString(6, event.idempotencyKey());
            ps.setInt(7, event.opacityPercent());
            ps.setInt(8, event.httpStatus());
            ps.setString(9, event.eventType());
            ps.setString(10, event.correlationId());
            ps.setTimestamp(11, Timestamp.from(event.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw dbError("Failed to insert stamp/QR usage event", ex);
        }
    }

    public long countUsageByTenant(String tenantId) {
        String sql = "SELECT COUNT(*) FROM " + TABLE_USAGE + " WHERE tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException ex) {
            throw dbError("Failed to count stamp/QR usage events", ex);
        }
    }

    public double averageOpacityByTenant(String tenantId) {
        String sql =
                "SELECT COALESCE(AVG(opacity_percent), 0) FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getDouble(1) : 0.0;
            }
        } catch (SQLException ex) {
            throw dbError("Failed to aggregate average opacity", ex);
        }
    }

    public List<UsageEventRecord> listRecentUsage(String tenantId, int limit) {
        String sql =
                "SELECT id, tenant_id, asset_id, operation, actor_id, idempotency_key, "
                        + "opacity_percent, http_status, event_type, correlation_id, created_at "
                        + "FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        List<UsageEventRecord> events = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(mapUsage(rs));
                }
            }
            return events;
        } catch (SQLException ex) {
            throw dbError("Failed to list stamp/QR usage events", ex);
        }
    }

    private static StampQrAssetRecord mapAsset(ResultSet rs) throws SQLException {
        return new StampQrAssetRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("asset_name"),
                rs.getString("asset_type"),
                rs.getString("payload_template"),
                rs.getInt("opacity_percent"),
                rs.getBoolean("include_timestamp"),
                rs.getString("seal_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static UsageEventRecord mapUsage(ResultSet rs) throws SQLException {
        return new UsageEventRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("asset_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("opacity_percent"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static ApiErrorException dbError(String message, SQLException ex) {
        return new ApiErrorException(500, "DATABASE_ERROR", message + ": " + ex.getMessage(), true);
    }
}
