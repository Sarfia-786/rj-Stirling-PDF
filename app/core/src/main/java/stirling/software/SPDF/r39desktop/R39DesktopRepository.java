package stirling.software.SPDF.r39desktop;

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

import stirling.software.SPDF.r39desktop.R39DesktopModels.ApiErrorException;
import stirling.software.SPDF.r39desktop.R39DesktopModels.DesktopReleaseRecord;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UsageEntry;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UsageSummaryResponse;

/**
 * JDBC repository for R43-F39 desktop releases and immutable usage ledger. Uses prepared statements
 * exclusively against the injected {@link DataSource} with strict tenant scoping on every query.
 */
@Repository
public class R39DesktopRepository {

    private static final String SELECT_RELEASE_COLUMNS =
            "id, tenant_id, idempotency_key, platform_target, release_channel, semver, "
                    + "min_os_version, artifact_url, artifact_sha256, signature_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private final DataSource dataSource;

    @Autowired
    public R39DesktopRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public DesktopReleaseRecord insert(DesktopReleaseRecord record) {
        String sql =
                "INSERT INTO rj_stirling_pdf_desktop_releases_f39 "
                        + "(id, tenant_id, idempotency_key, platform_target, release_channel, "
                        + "semver, min_os_version, artifact_url, artifact_sha256, signature_hmac, "
                        + "status, payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.platformTarget());
            ps.setString(5, record.releaseChannel());
            ps.setString(6, record.semver());
            ps.setString(7, record.minOsVersion());
            ps.setString(8, record.artifactUrl());
            ps.setString(9, record.artifactSha256());
            ps.setString(10, record.signatureHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setLong(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            if ("23505".equals(ex.getSQLState())) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "A release with this Idempotency-Key already exists for tenant");
            }
            throw new IllegalStateException("Failed to insert desktop release record", ex);
        }
    }

    public Optional<DesktopReleaseRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + SELECT_RELEASE_COLUMNS
                        + " FROM rj_stirling_pdf_desktop_releases_f39 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRelease(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load desktop release by id", ex);
        }
    }

    public Optional<DesktopReleaseRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + SELECT_RELEASE_COLUMNS
                        + " FROM rj_stirling_pdf_desktop_releases_f39 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRelease(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to load desktop release by idempotency key", ex);
        }
    }

    public List<DesktopReleaseRecord> listByTenant(
            String tenantId,
            String status,
            String platformTarget,
            String releaseChannel,
            int limit,
            int offset) {
        StringBuilder sql =
                new StringBuilder(
                        "SELECT "
                                + SELECT_RELEASE_COLUMNS
                                + " FROM rj_stirling_pdf_desktop_releases_f39 WHERE tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            params.add(status);
        }
        if (platformTarget != null && !platformTarget.isBlank()) {
            sql.append(" AND platform_target = ?");
            params.add(platformTarget);
        }
        if (releaseChannel != null && !releaseChannel.isBlank()) {
            sql.append(" AND release_channel = ?");
            params.add(releaseChannel);
        }
        sql.append(" ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);

        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                Object val = params.get(i);
                if (val instanceof Integer intVal) {
                    ps.setInt(i + 1, intVal);
                } else {
                    ps.setString(i + 1, val.toString());
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<DesktopReleaseRecord> results = new ArrayList<>();
                while (rs.next()) {
                    results.add(mapRelease(rs));
                }
                return results;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list desktop releases", ex);
        }
    }

    public Optional<DesktopReleaseRecord> updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String minOsVersion,
            String artifactUrl,
            String artifactSha256,
            String signatureHmac,
            String status,
            String payloadSha256,
            Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_desktop_releases_f39 "
                        + "SET min_os_version = ?, artifact_url = ?, artifact_sha256 = ?, "
                        + "signature_hmac = ?, status = ?, payload_sha256 = ?, "
                        + "version = version + 1, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, minOsVersion);
            ps.setString(2, artifactUrl);
            ps.setString(3, artifactSha256);
            ps.setString(4, signatureHmac);
            ps.setString(5, status);
            ps.setString(6, payloadSha256);
            ps.setTimestamp(7, Timestamp.from(updatedAt));
            ps.setString(8, tenantId);
            ps.setString(9, id);
            ps.setLong(10, expectedVersion);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update desktop release", ex);
        }
        return findById(tenantId, id);
    }

    public boolean deleteById(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_desktop_releases_f39 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete desktop release", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_desktop_usage_f39 "
                        + "(id, tenant_id, release_id, operation, actor_id, idempotency_key, "
                        + "http_status, event_type, correlation_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            if (entry.releaseId() == null) {
                ps.setNull(3, Types.VARCHAR);
            } else {
                ps.setString(3, entry.releaseId());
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
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record desktop usage entry", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        int clampedLimit = Math.max(1, Math.min(recentLimit, 200));
        String countSql =
                "SELECT operation, COUNT(*) AS op_count "
                        + "FROM rj_stirling_pdf_desktop_usage_f39 "
                        + "WHERE tenant_id = ? GROUP BY operation ORDER BY operation ASC";
        String recentSql =
                "SELECT id, tenant_id, release_id, operation, actor_id, idempotency_key, "
                        + "http_status, event_type, correlation_id, created_at "
                        + "FROM rj_stirling_pdf_desktop_usage_f39 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ?";

        Map<String, Long> operationCounts = new LinkedHashMap<>();
        long totalEvents = 0L;
        List<UsageEntry> recentEntries = new ArrayList<>();

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long count = rs.getLong("op_count");
                        operationCounts.put(rs.getString("operation"), count);
                        totalEvents += count;
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, clampedLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recentEntries.add(mapUsage(rs));
                    }
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize desktop usage", ex);
        }

        return new UsageSummaryResponse(tenantId, totalEvents, operationCounts, recentEntries);
    }

    private static DesktopReleaseRecord mapRelease(ResultSet rs) throws SQLException {
        return new DesktopReleaseRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("platform_target"),
                rs.getString("release_channel"),
                rs.getString("semver"),
                rs.getString("min_os_version"),
                rs.getString("artifact_url"),
                rs.getString("artifact_sha256"),
                rs.getString("signature_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static UsageEntry mapUsage(ResultSet rs) throws SQLException {
        return new UsageEntry(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("release_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                rs.getTimestamp("created_at").toInstant());
    }
}
