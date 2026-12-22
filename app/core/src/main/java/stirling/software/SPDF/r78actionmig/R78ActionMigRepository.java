package stirling.software.SPDF.r78actionmig;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationUsageRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.MigrationStatus;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.SourceVendor;

/** Pure JDBC repository backed directly by a Spring-managed DataSource. */
@Repository
public class R78ActionMigRepository {

    private static final String INSERT_MIGRATION_SQL =
            """
            INSERT INTO rj_stirling_pdf_action_migrations_f78 (
                id, tenant_id, idempotency_key, migration_name, source_vendor,
                step_count, dry_run_mode, preserve_metadata, migration_hmac,
                status, payload_sha256, version, created_by, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_BY_ID_SQL =
            """
            SELECT id, tenant_id, idempotency_key, migration_name, source_vendor,
                   step_count, dry_run_mode, preserve_metadata, migration_hmac,
                   status, payload_sha256, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_action_migrations_f78
            WHERE id = ? AND tenant_id = ?
            """;

    private static final String SELECT_BY_IDEM_KEY_SQL =
            """
            SELECT id, tenant_id, idempotency_key, migration_name, source_vendor,
                   step_count, dry_run_mode, preserve_metadata, migration_hmac,
                   status, payload_sha256, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_action_migrations_f78
            WHERE tenant_id = ? AND idempotency_key = ?
            """;

    private static final String SELECT_BY_TENANT_SQL =
            """
            SELECT id, tenant_id, idempotency_key, migration_name, source_vendor,
                   step_count, dry_run_mode, preserve_metadata, migration_hmac,
                   status, payload_sha256, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_action_migrations_f78
            WHERE tenant_id = ?
            ORDER BY created_at DESC
            LIMIT ?
            """;

    private static final String SELECT_BY_TENANT_AND_STATUS_SQL =
            """
            SELECT id, tenant_id, idempotency_key, migration_name, source_vendor,
                   step_count, dry_run_mode, preserve_metadata, migration_hmac,
                   status, payload_sha256, version, created_by, created_at, updated_at
            FROM rj_stirling_pdf_action_migrations_f78
            WHERE tenant_id = ? AND status = ?
            ORDER BY created_at DESC
            LIMIT ?
            """;

    private static final String UPDATE_STATUS_OPTIMISTIC_SQL =
            """
            UPDATE rj_stirling_pdf_action_migrations_f78
            SET status = ?, version = version + 1, updated_at = ?
            WHERE id = ? AND tenant_id = ? AND version = ?
            """;

    private static final String DELETE_BY_ID_SQL =
            """
            DELETE FROM rj_stirling_pdf_action_migrations_f78
            WHERE id = ? AND tenant_id = ?
            """;

    private static final String INSERT_USAGE_SQL =
            """
            INSERT INTO rj_stirling_pdf_action_migration_usage_f78 (
                id, tenant_id, migration_id, operation, actor_id,
                idempotency_key, step_count, http_status, event_type,
                correlation_id, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_USAGE_BY_MIGRATION_SQL =
            """
            SELECT id, tenant_id, migration_id, operation, actor_id,
                   idempotency_key, step_count, http_status, event_type,
                   correlation_id, created_at
            FROM rj_stirling_pdf_action_migration_usage_f78
            WHERE migration_id = ? AND tenant_id = ?
            ORDER BY created_at DESC
            LIMIT ?
            """;

    private final DataSource dataSource;

    @Autowired
    public R78ActionMigRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        this.dataSource = dataSource;
    }

    public ActionMigrationRecord insert(ActionMigrationRecord record) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(INSERT_MIGRATION_SQL)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.migrationName());
            ps.setString(5, record.sourceVendor().name());
            ps.setInt(6, record.stepCount());
            ps.setBoolean(7, record.dryRunMode());
            ps.setBoolean(8, record.preserveMetadata());
            ps.setString(9, record.migrationHmac());
            ps.setString(10, record.status().name());
            ps.setString(11, record.payloadSha256());
            ps.setInt(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert action migration record", ex);
        }
    }

    public Optional<ActionMigrationRecord> findByIdAndTenant(String id, String tenantId) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SELECT_BY_ID_SQL)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapMigrationRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load action migration by id", ex);
        }
    }

    public Optional<ActionMigrationRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SELECT_BY_IDEM_KEY_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapMigrationRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to load action migration by idempotency key", ex);
        }
    }

    public List<ActionMigrationRecord> listByTenant(
            String tenantId, MigrationStatus statusFilter, int limit) {
        String sql = statusFilter == null ? SELECT_BY_TENANT_SQL : SELECT_BY_TENANT_AND_STATUS_SQL;
        List<ActionMigrationRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            if (statusFilter == null) {
                ps.setInt(2, limit);
            } else {
                ps.setString(2, statusFilter.name());
                ps.setInt(3, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapMigrationRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list action migrations", ex);
        }
    }

    public boolean updateStatusWithVersion(
            String id,
            String tenantId,
            MigrationStatus newStatus,
            int expectedVersion,
            Instant updatedAt) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(UPDATE_STATUS_OPTIMISTIC_SQL)) {
            ps.setString(1, newStatus.name());
            ps.setTimestamp(2, Timestamp.from(updatedAt));
            ps.setString(3, id);
            ps.setString(4, tenantId);
            ps.setInt(5, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update action migration status", ex);
        }
    }

    public boolean deleteByIdAndTenant(String id, String tenantId) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(DELETE_BY_ID_SQL)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete action migration", ex);
        }
    }

    public ActionMigrationUsageRecord insertUsage(ActionMigrationUsageRecord usage) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(INSERT_USAGE_SQL)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.migrationId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            ps.setString(6, usage.idempotencyKey());
            ps.setInt(7, usage.stepCount());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert action migration usage event", ex);
        }
    }

    public List<ActionMigrationUsageRecord> listUsageByMigration(
            String migrationId, String tenantId, int limit) {
        List<ActionMigrationUsageRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SELECT_USAGE_BY_MIGRATION_SQL)) {
            ps.setString(1, migrationId);
            ps.setString(2, tenantId);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsageRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list action migration usage events", ex);
        }
    }

    private ActionMigrationRecord mapMigrationRow(ResultSet rs) throws SQLException {
        return new ActionMigrationRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("migration_name"),
                SourceVendor.valueOf(rs.getString("source_vendor")),
                rs.getInt("step_count"),
                rs.getBoolean("dry_run_mode"),
                rs.getBoolean("preserve_metadata"),
                rs.getString("migration_hmac"),
                MigrationStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private ActionMigrationUsageRecord mapUsageRow(ResultSet rs) throws SQLException {
        return new ActionMigrationUsageRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("migration_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("step_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                rs.getTimestamp("created_at").toInstant());
    }
}
