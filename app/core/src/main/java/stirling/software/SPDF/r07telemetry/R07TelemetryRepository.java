package stirling.software.SPDF.r07telemetry;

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

import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetrySampleRecord;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetrySloWindowRecord;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.UsageLedgerRecord;

/**
 * JDBC DataSource-backed repository for R43-F11 with tenant-scoped idempotency uniqueness,
 * optimistic locking, cascading deletes, and immutable usage ledger persistence.
 */
@Repository
public class R07TelemetryRepository {

    public record UpsertResult(TelemetrySloWindowRecord record, boolean created) {}

    private final DataSource dataSource;
    private final Map<String, TelemetrySloWindowRecord> windowsById = new ConcurrentHashMap<>();
    private final Map<String, String> idByTenantIdempotency = new ConcurrentHashMap<>();
    private final Map<String, List<TelemetrySampleRecord>> samplesByWindowId =
            new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    @Autowired
    public R07TelemetryRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public synchronized UpsertResult insertIdempotent(
            TelemetrySloWindowRecord candidate, TelemetrySampleRecord initialSample) {
        if (dataSource != null) {
            return insertIdempotentJdbc(candidate, initialSample);
        }
        String compositeKey = candidate.tenantId() + "::" + candidate.idempotencyKey();
        String existingId = idByTenantIdempotency.get(compositeKey);
        if (existingId != null) {
            TelemetrySloWindowRecord existing = windowsById.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                    throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                }
                return new UpsertResult(existing, false);
            }
        }
        windowsById.put(candidate.id(), candidate);
        idByTenantIdempotency.put(compositeKey, candidate.id());
        samplesByWindowId
                .computeIfAbsent(candidate.id(), k -> new CopyOnWriteArrayList<>())
                .add(initialSample);
        return new UpsertResult(candidate, true);
    }

    public Optional<TelemetrySloWindowRecord> findByIdAndTenant(String id, String tenantId) {
        if (dataSource != null) {
            return findByIdAndTenantJdbc(id, tenantId);
        }
        TelemetrySloWindowRecord rec = windowsById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public List<TelemetrySloWindowRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return windowsById.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(TelemetrySloWindowRecord::createdAt).reversed())
                .toList();
    }

    public synchronized Optional<TelemetrySloWindowRecord> updateOptimistic(
            TelemetrySloWindowRecord updated,
            long expectedVersion,
            TelemetrySampleRecord newSample) {
        if (dataSource != null) {
            return updateOptimisticJdbc(updated, expectedVersion, newSample);
        }
        TelemetrySloWindowRecord current = windowsById.get(updated.id());
        if (current == null || !current.tenantId().equals(updated.tenantId())) {
            return Optional.empty();
        }
        if (current.version() != expectedVersion) {
            throw new IllegalStateException("VERSION_CONFLICT");
        }
        windowsById.put(updated.id(), updated);
        samplesByWindowId
                .computeIfAbsent(updated.id(), k -> new CopyOnWriteArrayList<>())
                .add(newSample);
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String id, String tenantId) {
        if (dataSource != null) {
            return deleteCascadeJdbc(id, tenantId);
        }
        TelemetrySloWindowRecord existing = windowsById.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        windowsById.remove(id);
        idByTenantIdempotency.remove(tenantId + "::" + existing.idempotencyKey());
        samplesByWindowId.remove(id);
        return true;
    }

    public List<TelemetrySampleRecord> listSamples(String windowId, String tenantId) {
        if (dataSource != null) {
            return listSamplesJdbc(windowId, tenantId);
        }
        return samplesByWindowId.getOrDefault(windowId, List.of()).stream()
                .filter(s -> s.tenantId().equals(tenantId))
                .toList();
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

    private UpsertResult insertIdempotentJdbc(
            TelemetrySloWindowRecord c, TelemetrySampleRecord sample) {
        String lookupSql =
                "SELECT * FROM rj_stirling_pdf_telemetry_slo_windows_f11 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(lookupSql)) {
            ps.setString(1, c.tenantId());
            ps.setString(2, c.idempotencyKey());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    TelemetrySloWindowRecord existing = mapWindow(rs);
                    if (!existing.payloadSha256().equals(c.payloadSha256())) {
                        throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                    }
                    return new UpsertResult(existing, false);
                }
            }
            String insertSql =
                    "INSERT INTO rj_stirling_pdf_telemetry_slo_windows_f11 "
                            + "(id, tenant_id, idempotency_key, service_name, window_minutes, "
                            + "error_rate_budget, p95_latency_budget_ms, base_sample_rate, "
                            + "effective_sample_rate, observed_latency_ms, error_count, request_count, "
                            + "trace_retained, retention_reason, slo_breached, degraded_mode, "
                            + "payload_sha256, version, created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                ins.setString(1, c.id());
                ins.setString(2, c.tenantId());
                ins.setString(3, c.idempotencyKey());
                ins.setString(4, c.serviceName());
                ins.setInt(5, c.windowMinutes());
                ins.setDouble(6, c.errorRateBudget());
                ins.setDouble(7, c.p95LatencyBudgetMs());
                ins.setDouble(8, c.baseSampleRate());
                ins.setDouble(9, c.effectiveSampleRate());
                ins.setDouble(10, c.observedLatencyMs());
                ins.setLong(11, c.errorCount());
                ins.setLong(12, c.requestCount());
                ins.setBoolean(13, c.traceRetained());
                ins.setString(14, c.retentionReason());
                ins.setBoolean(15, c.sloBreached());
                ins.setBoolean(16, c.degradedMode());
                ins.setString(17, c.payloadSha256());
                ins.setLong(18, c.version());
                ins.setString(19, c.createdBy());
                ins.setTimestamp(20, Timestamp.from(c.createdAt()));
                ins.setTimestamp(21, Timestamp.from(c.updatedAt()));
                ins.executeUpdate();
            }
            insertSampleJdbc(conn, sample);
            return new UpsertResult(c, true);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error inserting R43-F11 telemetry window", ex);
        }
    }

    private void insertSampleJdbc(Connection conn, TelemetrySampleRecord s) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_telemetry_samples_f11 "
                        + "(sample_id, window_id, tenant_id, trace_id, latency_ms, is_error, "
                        + "cost_anomaly, retained, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, s.sampleId());
            ps.setString(2, s.windowId());
            ps.setString(3, s.tenantId());
            ps.setString(4, s.traceId());
            ps.setDouble(5, s.latencyMs());
            ps.setBoolean(6, s.error());
            ps.setBoolean(7, s.costAnomaly());
            ps.setBoolean(8, s.retained());
            ps.setTimestamp(9, Timestamp.from(s.recordedAt()));
            ps.executeUpdate();
        }
    }

    private Optional<TelemetrySloWindowRecord> findByIdAndTenantJdbc(String id, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_telemetry_slo_windows_f11 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapWindow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error reading R43-F11 window", ex);
        }
    }

    private List<TelemetrySloWindowRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_telemetry_slo_windows_f11 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<TelemetrySloWindowRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapWindow(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F11 windows", ex);
        }
    }

    private Optional<TelemetrySloWindowRecord> updateOptimisticJdbc(
            TelemetrySloWindowRecord u, long expectedVersion, TelemetrySampleRecord sample) {
        Optional<TelemetrySloWindowRecord> current = findByIdAndTenantJdbc(u.id(), u.tenantId());
        if (current.isEmpty()) {
            return Optional.empty();
        }
        String sql =
                "UPDATE rj_stirling_pdf_telemetry_slo_windows_f11 SET "
                        + "effective_sample_rate = ?, observed_latency_ms = ?, error_count = ?, "
                        + "request_count = ?, trace_retained = ?, retention_reason = ?, "
                        + "slo_breached = ?, degraded_mode = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setDouble(1, u.effectiveSampleRate());
            ps.setDouble(2, u.observedLatencyMs());
            ps.setLong(3, u.errorCount());
            ps.setLong(4, u.requestCount());
            ps.setBoolean(5, u.traceRetained());
            ps.setString(6, u.retentionReason());
            ps.setBoolean(7, u.sloBreached());
            ps.setBoolean(8, u.degradedMode());
            ps.setLong(9, u.version());
            ps.setTimestamp(10, Timestamp.from(u.updatedAt()));
            ps.setString(11, u.id());
            ps.setString(12, u.tenantId());
            ps.setLong(13, expectedVersion);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("VERSION_CONFLICT");
            }
            insertSampleJdbc(conn, sample);
            return Optional.of(u);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error updating R43-F11 window", ex);
        }
    }

    private boolean deleteCascadeJdbc(String id, String tenantId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_telemetry_slo_windows_f11 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error deleting R43-F11 window", ex);
        }
    }

    private List<TelemetrySampleRecord> listSamplesJdbc(String windowId, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_telemetry_samples_f11 "
                        + "WHERE window_id = ? AND tenant_id = ? ORDER BY recorded_at ASC";
        List<TelemetrySampleRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, windowId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new TelemetrySampleRecord(
                                    rs.getString("sample_id"),
                                    rs.getString("window_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("trace_id"),
                                    rs.getDouble("latency_ms"),
                                    rs.getBoolean("is_error"),
                                    rs.getBoolean("cost_anomaly"),
                                    rs.getBoolean("retained"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F11 samples", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_telemetry_usage_f11 "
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
            throw new IllegalStateException("JDBC error appending R43-F11 usage", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_telemetry_usage_f11 "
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
            throw new IllegalStateException("JDBC error reading R43-F11 usage ledger", ex);
        }
    }

    private static TelemetrySloWindowRecord mapWindow(ResultSet rs) throws SQLException {
        return new TelemetrySloWindowRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("service_name"),
                rs.getInt("window_minutes"),
                rs.getDouble("error_rate_budget"),
                rs.getDouble("p95_latency_budget_ms"),
                rs.getDouble("base_sample_rate"),
                rs.getDouble("effective_sample_rate"),
                rs.getDouble("observed_latency_ms"),
                rs.getLong("error_count"),
                rs.getLong("request_count"),
                rs.getBoolean("trace_retained"),
                rs.getString("retention_reason"),
                rs.getBoolean("slo_breached"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
