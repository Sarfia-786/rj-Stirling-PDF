package stirling.software.SPDF.r21perf;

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

import stirling.software.SPDF.r21perf.R21PerfModels.PerfBenchmarkRecord;
import stirling.software.SPDF.r21perf.R21PerfModels.PerfSampleRecord;
import stirling.software.SPDF.r21perf.R21PerfModels.UsageLedgerRecord;

/**
 * JDBC DataSource-backed repository for R43-F21 performance benchmarks, samples, and immutable
 * usage ledger with tenant-scoped idempotency uniqueness and optimistic locking.
 */
@Repository
public class R21PerfRepository {

    public record UpsertResult(PerfBenchmarkRecord record, boolean created) {}

    private final DataSource dataSource;
    private final Map<String, PerfBenchmarkRecord> recordsById = new ConcurrentHashMap<>();
    private final Map<String, String> idByTenantIdempotency = new ConcurrentHashMap<>();
    private final Map<String, List<PerfSampleRecord>> samplesByBenchId = new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    @Autowired
    public R21PerfRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public synchronized UpsertResult insertIdempotent(
            PerfBenchmarkRecord candidate, PerfSampleRecord initialSample) {
        if (dataSource != null) {
            return insertIdempotentJdbc(candidate, initialSample);
        }
        String compositeKey = candidate.tenantId() + "::" + candidate.idempotencyKey();
        String existingId = idByTenantIdempotency.get(compositeKey);
        if (existingId != null) {
            PerfBenchmarkRecord existing = recordsById.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                    throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                }
                return new UpsertResult(existing, false);
            }
        }
        recordsById.put(candidate.id(), candidate);
        idByTenantIdempotency.put(compositeKey, candidate.id());
        samplesByBenchId
                .computeIfAbsent(candidate.id(), k -> new CopyOnWriteArrayList<>())
                .add(initialSample);
        return new UpsertResult(candidate, true);
    }

    public Optional<PerfBenchmarkRecord> findByIdAndTenant(String id, String tenantId) {
        if (dataSource != null) {
            return findByIdAndTenantJdbc(id, tenantId);
        }
        PerfBenchmarkRecord rec = recordsById.get(id);
        return (rec != null && rec.tenantId().equals(tenantId))
                ? Optional.of(rec)
                : Optional.empty();
    }

    public List<PerfBenchmarkRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return recordsById.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(PerfBenchmarkRecord::createdAt).reversed())
                .toList();
    }

    public synchronized Optional<PerfBenchmarkRecord> updateOptimistic(
            PerfBenchmarkRecord updated, long expectedVersion, PerfSampleRecord sample) {
        if (dataSource != null) {
            return updateOptimisticJdbc(updated, expectedVersion, sample);
        }
        PerfBenchmarkRecord current = recordsById.get(updated.id());
        if (current == null || !current.tenantId().equals(updated.tenantId())) {
            return Optional.empty();
        }
        if (current.version() != expectedVersion) {
            throw new IllegalStateException("VERSION_CONFLICT");
        }
        recordsById.put(updated.id(), updated);
        if (sample != null) {
            samplesByBenchId
                    .computeIfAbsent(updated.id(), k -> new CopyOnWriteArrayList<>())
                    .add(sample);
        }
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String id, String tenantId) {
        if (dataSource != null) {
            return deleteCascadeJdbc(id, tenantId);
        }
        PerfBenchmarkRecord existing = recordsById.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        recordsById.remove(id);
        idByTenantIdempotency.remove(tenantId + "::" + existing.idempotencyKey());
        samplesByBenchId.remove(id);
        return true;
    }

    public List<PerfSampleRecord> listSamples(String benchmarkId, String tenantId) {
        if (dataSource != null) {
            return listSamplesJdbc(benchmarkId, tenantId);
        }
        return samplesByBenchId.getOrDefault(benchmarkId, List.of()).stream()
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

    private UpsertResult insertIdempotentJdbc(PerfBenchmarkRecord c, PerfSampleRecord sample) {
        String lookupSql =
                "SELECT * FROM rj_stirling_pdf_perf_benchmark_runs_f21 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(lookupSql)) {
            ps.setString(1, c.tenantId());
            ps.setString(2, c.idempotencyKey());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    PerfBenchmarkRecord existing = mapRecord(rs);
                    if (!existing.payloadSha256().equals(c.payloadSha256())) {
                        throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                    }
                    return new UpsertResult(existing, false);
                }
            }
            String insertSql =
                    "INSERT INTO rj_stirling_pdf_perf_benchmark_runs_f21 "
                            + "(id, tenant_id, idempotency_key, cache_key, route_pattern, "
                            + "ttl_seconds, baseline_p95_ms, observed_p95_ms, reduction_pct, "
                            + "etag_sha256, coalesced_hits, status, degraded_mode, payload_sha256, "
                            + "version, created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                ins.setString(1, c.id());
                ins.setString(2, c.tenantId());
                ins.setString(3, c.idempotencyKey());
                ins.setString(4, c.cacheKey());
                ins.setString(5, c.routePattern());
                ins.setInt(6, c.ttlSeconds());
                ins.setLong(7, c.baselineP95Ms());
                ins.setLong(8, c.observedP95Ms());
                ins.setDouble(9, c.reductionPct());
                ins.setString(10, c.etagSha256());
                ins.setLong(11, c.coalescedHits());
                ins.setString(12, c.status());
                ins.setBoolean(13, c.degradedMode());
                ins.setString(14, c.payloadSha256());
                ins.setLong(15, c.version());
                ins.setString(16, c.createdBy());
                ins.setTimestamp(17, Timestamp.from(c.createdAt()));
                ins.setTimestamp(18, Timestamp.from(c.updatedAt()));
                ins.executeUpdate();
            }
            insertSampleJdbc(conn, sample);
            return new UpsertResult(c, true);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error inserting R43-F21 benchmark", ex);
        }
    }

    private void insertSampleJdbc(Connection conn, PerfSampleRecord s) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_perf_samples_f21 "
                        + "(sample_id, benchmark_id, tenant_id, observed_p95_ms, cache_hit, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, s.sampleId());
            ps.setString(2, s.benchmarkId());
            ps.setString(3, s.tenantId());
            ps.setLong(4, s.observedP95Ms());
            ps.setBoolean(5, s.cacheHit());
            ps.setTimestamp(6, Timestamp.from(s.recordedAt()));
            ps.executeUpdate();
        }
    }

    private Optional<PerfBenchmarkRecord> findByIdAndTenantJdbc(String id, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_perf_benchmark_runs_f21 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error finding R43-F21 benchmark", ex);
        }
    }

    private List<PerfBenchmarkRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_perf_benchmark_runs_f21 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<PerfBenchmarkRecord> out = new ArrayList<>();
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
            throw new IllegalStateException("JDBC error listing R43-F21 benchmarks", ex);
        }
    }

    private Optional<PerfBenchmarkRecord> updateOptimisticJdbc(
            PerfBenchmarkRecord u, long expectedVersion, PerfSampleRecord sample) {
        if (findByIdAndTenantJdbc(u.id(), u.tenantId()).isEmpty()) {
            return Optional.empty();
        }
        String sql =
                "UPDATE rj_stirling_pdf_perf_benchmark_runs_f21 SET "
                        + "ttl_seconds = ?, observed_p95_ms = ?, reduction_pct = ?, "
                        + "etag_sha256 = ?, coalesced_hits = ?, status = ?, degraded_mode = ?, "
                        + "version = ?, updated_at = ? WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, u.ttlSeconds());
            ps.setLong(2, u.observedP95Ms());
            ps.setDouble(3, u.reductionPct());
            ps.setString(4, u.etagSha256());
            ps.setLong(5, u.coalescedHits());
            ps.setString(6, u.status());
            ps.setBoolean(7, u.degradedMode());
            ps.setLong(8, u.version());
            ps.setTimestamp(9, Timestamp.from(u.updatedAt()));
            ps.setString(10, u.id());
            ps.setString(11, u.tenantId());
            ps.setLong(12, expectedVersion);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("VERSION_CONFLICT");
            }
            if (sample != null) {
                insertSampleJdbc(conn, sample);
            }
            return Optional.of(u);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error updating R43-F21 benchmark", ex);
        }
    }

    private boolean deleteCascadeJdbc(String id, String tenantId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_perf_benchmark_runs_f21 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error deleting R43-F21 benchmark", ex);
        }
    }

    private List<PerfSampleRecord> listSamplesJdbc(String benchmarkId, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_perf_samples_f21 "
                        + "WHERE benchmark_id = ? AND tenant_id = ? ORDER BY recorded_at ASC";
        List<PerfSampleRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, benchmarkId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new PerfSampleRecord(
                                    rs.getString("sample_id"),
                                    rs.getString("benchmark_id"),
                                    rs.getString("tenant_id"),
                                    rs.getLong("observed_p95_ms"),
                                    rs.getBoolean("cache_hit"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F21 samples", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_perf_usage_f21 "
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
            throw new IllegalStateException("JDBC error appending R43-F21 usage", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_perf_usage_f21 WHERE tenant_id = ? ORDER BY recorded_at ASC";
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
            throw new IllegalStateException("JDBC error listing R43-F21 usage", ex);
        }
    }

    private static PerfBenchmarkRecord mapRecord(ResultSet rs) throws SQLException {
        return new PerfBenchmarkRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("cache_key"),
                rs.getString("route_pattern"),
                rs.getInt("ttl_seconds"),
                rs.getLong("baseline_p95_ms"),
                rs.getLong("observed_p95_ms"),
                rs.getDouble("reduction_pct"),
                rs.getString("etag_sha256"),
                rs.getLong("coalesced_hits"),
                rs.getString("status"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
