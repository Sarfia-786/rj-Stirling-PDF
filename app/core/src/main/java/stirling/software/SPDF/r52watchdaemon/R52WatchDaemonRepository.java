package stirling.software.SPDF.r52watchdaemon;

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

import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.DaemonStatus;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.R52WatchDaemonException;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.SourceType;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.UsageLedgerRecord;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.WatchDaemonRecord;

/**
 * JDBC-backed repository for R43-F52 watched-folder and S3/R2 batch daemons and immutable usage
 * ledger. Uses a real injected DataSource with strict tenant scoping and no in-memory fallback.
 */
@Repository
public class R52WatchDaemonRepository {

    private static final String TABLE_DAEMONS = "rj_stirling_pdf_watch_daemons_f52";
    private static final String TABLE_USAGE = "rj_stirling_pdf_watch_daemon_usage_f52";

    private static final String DAEMON_COLUMNS =
            "id, tenant_id, idempotency_key, daemon_name, source_type, source_uri, "
                    + "poll_interval_sec, max_batch_size, delete_on_success, daemon_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, daemon_id, operation, actor_id, idempotency_key, max_batch_size, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R52WatchDaemonRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public WatchDaemonRecord insertDaemon(WatchDaemonRecord daemon) {
        String sql =
                "INSERT INTO "
                        + TABLE_DAEMONS
                        + " ("
                        + DAEMON_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, daemon.id());
            ps.setString(2, daemon.tenantId());
            ps.setString(3, daemon.idempotencyKey());
            ps.setString(4, daemon.daemonName());
            ps.setString(5, daemon.sourceType().name());
            ps.setString(6, daemon.sourceUri());
            ps.setInt(7, daemon.pollIntervalSec());
            ps.setInt(8, daemon.maxBatchSize());
            ps.setBoolean(9, daemon.deleteOnSuccess());
            ps.setString(10, daemon.daemonHmac());
            ps.setString(11, daemon.status().name());
            ps.setString(12, daemon.payloadSha256());
            ps.setInt(13, daemon.version());
            ps.setString(14, daemon.createdBy());
            ps.setTimestamp(15, Timestamp.from(daemon.createdAt()));
            ps.setTimestamp(16, Timestamp.from(daemon.updatedAt()));
            ps.executeUpdate();
            return daemon;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert watch daemon", ex);
        }
    }

    public Optional<WatchDaemonRecord> findDaemonById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + DAEMON_COLUMNS
                        + " FROM "
                        + TABLE_DAEMONS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapDaemon(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to read watch daemon", ex);
        }
    }

    public Optional<WatchDaemonRecord> findDaemonByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + DAEMON_COLUMNS
                        + " FROM "
                        + TABLE_DAEMONS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapDaemon(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to query watch daemon by idempotency key", ex);
        }
    }

    public List<WatchDaemonRecord> listDaemons(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + DAEMON_COLUMNS
                        + " FROM "
                        + TABLE_DAEMONS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<WatchDaemonRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapDaemon(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list watch daemons", ex);
        }
    }

    public boolean updateDaemonOptimistic(WatchDaemonRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_DAEMONS
                        + " SET daemon_name = ?, source_type = ?, source_uri = ?, "
                        + "poll_interval_sec = ?, max_batch_size = ?, delete_on_success = ?, "
                        + "daemon_hmac = ?, status = ?, payload_sha256 = ?, "
                        + "version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.daemonName());
            ps.setString(2, updated.sourceType().name());
            ps.setString(3, updated.sourceUri());
            ps.setInt(4, updated.pollIntervalSec());
            ps.setInt(5, updated.maxBatchSize());
            ps.setBoolean(6, updated.deleteOnSuccess());
            ps.setString(7, updated.daemonHmac());
            ps.setString(8, updated.status().name());
            ps.setString(9, updated.payloadSha256());
            ps.setInt(10, updated.version());
            ps.setTimestamp(11, Timestamp.from(updated.updatedAt()));
            ps.setString(12, updated.id());
            ps.setString(13, updated.tenantId());
            ps.setInt(14, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update watch daemon", ex);
        }
    }

    public boolean deleteDaemon(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_DAEMONS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete watch daemon", ex);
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
            ps.setString(3, usage.daemonId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.maxBatchSize());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to append usage ledger record", ex);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String daemonIdFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        boolean filterByDaemon = daemonIdFilter != null && !daemonIdFilter.isBlank();
        String sql =
                filterByDaemon
                        ? "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? AND daemon_id = ? "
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
            if (filterByDaemon) {
                ps.setString(2, daemonIdFilter.trim());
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
            throw translateSqlException("Failed to list usage ledger records", ex);
        }
    }

    private static WatchDaemonRecord mapDaemon(ResultSet rs) throws SQLException {
        return new WatchDaemonRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("daemon_name"),
                SourceType.valueOf(rs.getString("source_type")),
                rs.getString("source_uri"),
                rs.getInt("poll_interval_sec"),
                rs.getInt("max_batch_size"),
                rs.getBoolean("delete_on_success"),
                rs.getString("daemon_hmac"),
                DaemonStatus.valueOf(rs.getString("status")),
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
                rs.getString("daemon_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("max_batch_size"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R52WatchDaemonException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R52WatchDaemonException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R52WatchDaemonException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
