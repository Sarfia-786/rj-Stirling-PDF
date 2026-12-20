package stirling.software.SPDF.r73airgapk8s;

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

import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.ApiErrorException;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.HelmReleaseRecord;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.UsageEventRecord;

/**
 * JDBC-backed repository for R43-F73 (Sovereign Air-Gapped K8s Helm Suite).
 *
 * <p>Operates strictly against the injected {@link DataSource} with no in-memory fallback.
 */
@Repository
public class R73AirgapK8sRepository {

    private static final String TABLE_RELEASES = "rj_stirling_pdf_airgap_helm_f73";
    private static final String TABLE_USAGE = "rj_stirling_pdf_airgap_helm_usage_f73";

    private static final String SELECT_COLUMNS =
            "id, tenant_id, idempotency_key, release_name, k8s_namespace, registry_mirror_uri, "
                    + "replica_count, fips_strict_mode, egress_deny_all, manifest_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private final DataSource dataSource;

    @Autowired
    public R73AirgapK8sRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public HelmReleaseRecord insert(HelmReleaseRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_RELEASES
                        + " ("
                        + SELECT_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.releaseName());
            ps.setString(5, record.k8sNamespace());
            ps.setString(6, record.registryMirrorUri());
            ps.setInt(7, record.replicaCount());
            ps.setBoolean(8, record.fipsStrictMode());
            ps.setBoolean(9, record.egressDenyAll());
            ps.setString(10, record.manifestHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setLong(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            if (isUniqueConstraintViolation(ex)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "A Helm release with this idempotency key already exists for the tenant");
            }
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to persist Helm release: " + ex.getMessage());
        }
    }

    public Optional<HelmReleaseRecord> findByTenantAndId(String tenantId, String id) {
        String sql =
                "SELECT "
                        + SELECT_COLUMNS
                        + " FROM "
                        + TABLE_RELEASES
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRelease(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to load Helm release: " + ex.getMessage());
        }
    }

    public Optional<HelmReleaseRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + SELECT_COLUMNS
                        + " FROM "
                        + TABLE_RELEASES
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRelease(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500,
                    "DATABASE_ERROR",
                    "Failed to lookup Helm release by idempotency key: " + ex.getMessage());
        }
    }

    public List<HelmReleaseRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean filterStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT "
                        + SELECT_COLUMNS
                        + " FROM "
                        + TABLE_RELEASES
                        + " WHERE tenant_id = ?"
                        + (filterStatus ? " AND status = ?" : "")
                        + " ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?";
        List<HelmReleaseRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (filterStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapRelease(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to list Helm releases: " + ex.getMessage());
        }
    }

    public boolean updateWithVersionCheck(HelmReleaseRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_RELEASES
                        + " SET release_name = ?, k8s_namespace = ?, registry_mirror_uri = ?, "
                        + "replica_count = ?, fips_strict_mode = ?, egress_deny_all = ?, "
                        + "manifest_hmac = ?, status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.releaseName());
            ps.setString(2, updated.k8sNamespace());
            ps.setString(3, updated.registryMirrorUri());
            ps.setInt(4, updated.replicaCount());
            ps.setBoolean(5, updated.fipsStrictMode());
            ps.setBoolean(6, updated.egressDenyAll());
            ps.setString(7, updated.manifestHmac());
            ps.setString(8, updated.status());
            ps.setString(9, updated.payloadSha256());
            ps.setLong(10, updated.version());
            ps.setTimestamp(11, Timestamp.from(updated.updatedAt()));
            ps.setString(12, updated.tenantId());
            ps.setString(13, updated.id());
            ps.setLong(14, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to update Helm release: " + ex.getMessage());
        }
    }

    public boolean deleteByTenantAndId(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_RELEASES + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to delete Helm release: " + ex.getMessage());
        }
    }

    public void insertUsageEvent(UsageEventRecord event) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, release_id, operation, actor_id, idempotency_key, "
                        + "replica_count, http_status, event_type, correlation_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.id());
            ps.setString(2, event.tenantId());
            ps.setString(3, event.releaseId());
            ps.setString(4, event.operation());
            ps.setString(5, event.actorId());
            ps.setString(6, event.idempotencyKey());
            ps.setInt(7, event.replicaCount());
            ps.setInt(8, event.httpStatus());
            ps.setString(9, event.eventType());
            ps.setString(10, event.correlationId());
            ps.setTimestamp(11, Timestamp.from(event.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500,
                    "DATABASE_ERROR",
                    "Failed to record Helm usage audit event: " + ex.getMessage());
        }
    }

    public List<UsageEventRecord> listUsageByTenant(String tenantId, int limit) {
        String sql =
                "SELECT id, tenant_id, release_id, operation, actor_id, idempotency_key, "
                        + "replica_count, http_status, event_type, correlation_id, created_at "
                        + "FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ?";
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
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to query Helm usage events: " + ex.getMessage());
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
            throw new ApiErrorException(
                    500, "DATABASE_ERROR", "Failed to count Helm usage events: " + ex.getMessage());
        }
    }

    public long sumReplicasUsageByTenant(String tenantId) {
        String sql =
                "SELECT COALESCE(SUM(replica_count), 0) FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException ex) {
            throw new ApiErrorException(
                    500,
                    "DATABASE_ERROR",
                    "Failed to aggregate Helm replica usage: " + ex.getMessage());
        }
    }

    private static HelmReleaseRecord mapRelease(ResultSet rs) throws SQLException {
        return new HelmReleaseRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("release_name"),
                rs.getString("k8s_namespace"),
                rs.getString("registry_mirror_uri"),
                rs.getInt("replica_count"),
                rs.getBoolean("fips_strict_mode"),
                rs.getBoolean("egress_deny_all"),
                rs.getString("manifest_hmac"),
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
                rs.getString("release_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("replica_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        return state != null && state.startsWith("23");
    }
}
