package stirling.software.SPDF.r23analytics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r23analytics.R23AnalyticsModels.ReportScheduleRecord;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.UsageLedgerRecord;

/**
 * JDBC DataSource-backed repository for R43-F23 embedded analytics schedules, embed token audit,
 * and immutable usage ledger.
 */
@Repository
public class R23AnalyticsRepository {

    public record UpsertResult(ReportScheduleRecord record, boolean created) {}

    private final DataSource dataSource;
    private final Map<String, ReportScheduleRecord> schedulesById = new ConcurrentHashMap<>();
    private final Map<String, String> idByTenantIdempotency = new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    @Autowired
    public R23AnalyticsRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public synchronized UpsertResult insertIdempotent(ReportScheduleRecord candidate) {
        if (dataSource != null) {
            return insertIdempotentJdbc(candidate);
        }
        String compositeKey = candidate.tenantId() + "::" + candidate.idempotencyKey();
        String existingId = idByTenantIdempotency.get(compositeKey);
        if (existingId != null) {
            ReportScheduleRecord existing = schedulesById.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                    throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                }
                return new UpsertResult(existing, false);
            }
        }
        schedulesById.put(candidate.id(), candidate);
        idByTenantIdempotency.put(compositeKey, candidate.id());
        return new UpsertResult(candidate, true);
    }

    public Optional<ReportScheduleRecord> findByIdAndTenant(String id, String tenantId) {
        if (dataSource != null) {
            return findByIdAndTenantJdbc(id, tenantId);
        }
        ReportScheduleRecord rec = schedulesById.get(id);
        return (rec != null && rec.tenantId().equals(tenantId))
                ? Optional.of(rec)
                : Optional.empty();
    }

    public List<ReportScheduleRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return schedulesById.values().stream()
                .filter(s -> s.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(ReportScheduleRecord::createdAt).reversed())
                .toList();
    }

    public synchronized Optional<ReportScheduleRecord> updateOptimistic(
            ReportScheduleRecord updated, long expectedVersion) {
        if (dataSource != null) {
            return updateOptimisticJdbc(updated, expectedVersion);
        }
        ReportScheduleRecord current = schedulesById.get(updated.id());
        if (current == null || !current.tenantId().equals(updated.tenantId())) {
            return Optional.empty();
        }
        if (current.version() != expectedVersion) {
            throw new IllegalStateException("VERSION_CONFLICT");
        }
        schedulesById.put(updated.id(), updated);
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String id, String tenantId) {
        if (dataSource != null) {
            return deleteCascadeJdbc(id, tenantId);
        }
        ReportScheduleRecord existing = schedulesById.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        schedulesById.remove(id);
        idByTenantIdempotency.remove(tenantId + "::" + existing.idempotencyKey());
        return true;
    }

    public void appendUsage(UsageLedgerRecord entry) {
        if (dataSource != null) {
            appendUsageJdbc(entry);
            return;
        }
        usageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId) {
        if (dataSource != null) {
            return listUsageByTenantJdbc(tenantId);
        }
        return usageLedger.stream().filter(u -> u.tenantId().equals(tenantId)).toList();
    }

    private UpsertResult insertIdempotentJdbc(ReportScheduleRecord c) {
        String lookupSql =
                "SELECT * FROM rj_stirling_pdf_report_schedules_f23 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(lookupSql)) {
            ps.setString(1, c.tenantId());
            ps.setString(2, c.idempotencyKey());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    ReportScheduleRecord existing = mapRecord(rs);
                    if (!existing.payloadSha256().equals(c.payloadSha256())) {
                        throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                    }
                    return new UpsertResult(existing, false);
                }
            }
            String insertSql =
                    "INSERT INTO rj_stirling_pdf_report_schedules_f23 "
                            + "(id, tenant_id, idempotency_key, dashboard_key, title, cron_schedule, "
                            + "widget_count, ttl_minutes, status, last_embed_jti, payload_sha256, "
                            + "version, created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                ins.setString(1, c.id());
                ins.setString(2, c.tenantId());
                ins.setString(3, c.idempotencyKey());
                ins.setString(4, c.dashboardKey());
                ins.setString(5, c.title());
                ins.setString(6, c.cronSchedule());
                ins.setInt(7, c.widgetCount());
                ins.setInt(8, c.ttlMinutes());
                ins.setString(9, c.status());
                ins.setString(10, c.lastEmbedJti());
                ins.setString(11, c.payloadSha256());
                ins.setLong(12, c.version());
                ins.setString(13, c.createdBy());
                ins.setTimestamp(14, Timestamp.from(c.createdAt()));
                ins.setTimestamp(15, Timestamp.from(c.updatedAt()));
                ins.executeUpdate();
            }
            return new UpsertResult(c, true);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error inserting R43-F23 schedule", ex);
        }
    }

    private Optional<ReportScheduleRecord> findByIdAndTenantJdbc(String id, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_report_schedules_f23 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error finding R43-F23 schedule", ex);
        }
    }

    private List<ReportScheduleRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_report_schedules_f23 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<ReportScheduleRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F23 schedules", ex);
        }
    }

    private Optional<ReportScheduleRecord> updateOptimisticJdbc(
            ReportScheduleRecord u, long expectedVersion) {
        if (findByIdAndTenantJdbc(u.id(), u.tenantId()).isEmpty()) {
            return Optional.empty();
        }
        String sql =
                "UPDATE rj_stirling_pdf_report_schedules_f23 SET "
                        + "cron_schedule = ?, status = ?, last_embed_jti = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, u.cronSchedule());
            ps.setString(2, u.status());
            ps.setString(3, u.lastEmbedJti());
            ps.setLong(4, u.version());
            ps.setTimestamp(5, Timestamp.from(u.updatedAt()));
            ps.setString(6, u.id());
            ps.setString(7, u.tenantId());
            ps.setLong(8, expectedVersion);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("VERSION_CONFLICT");
            }
            return Optional.of(u);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error updating R43-F23 schedule", ex);
        }
    }

    private boolean deleteCascadeJdbc(String id, String tenantId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_report_schedules_f23 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error deleting R43-F23 schedule", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_report_usage_f23 "
                        + "(usage_id, tenant_id, principal_id, operation, resource_id, "
                        + "server_latency_ms, status_code, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.usageId());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.principalId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.resourceId());
            ps.setLong(6, entry.serverLatencyMs());
            ps.setInt(7, entry.statusCode());
            ps.setTimestamp(8, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error appending R43-F23 usage", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_report_usage_f23 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at ASC";
        List<UsageLedgerRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new UsageLedgerRecord(
                                    rs.getString("usage_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("principal_id"),
                                    rs.getString("operation"),
                                    rs.getString("resource_id"),
                                    rs.getLong("server_latency_ms"),
                                    rs.getInt("status_code"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F23 usage", ex);
        }
    }

    private static ReportScheduleRecord mapRecord(ResultSet rs) throws SQLException {
        return new ReportScheduleRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("dashboard_key"),
                rs.getString("title"),
                rs.getString("cron_schedule"),
                rs.getInt("widget_count"),
                rs.getInt("ttl_minutes"),
                rs.getString("status"),
                rs.getString("last_embed_jti"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
