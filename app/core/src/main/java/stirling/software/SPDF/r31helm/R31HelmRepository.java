package stirling.software.SPDF.r31helm;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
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

import stirling.software.SPDF.r31helm.R31HelmModels.HelmBundleRecord;
import stirling.software.SPDF.r31helm.R31HelmModels.UsageLedgerRecord;

@Repository
public class R31HelmRepository {

    public static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String VERSION_CONFLICT = "VERSION_CONFLICT";

    private final DataSource dataSource;
    private final Map<String, HelmBundleRecord> records = new ConcurrentHashMap<>();
    private final Map<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    public R31HelmRepository() {
        this.dataSource = null;
    }

    @Autowired
    public R31HelmRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public HelmBundleRecord save(HelmBundleRecord r) {
        if (dataSource != null) {
            return saveJdbc(r);
        }
        String key = r.tenantId() + "|" + r.idempotencyKey();
        String existingId = idempotencyIndex.putIfAbsent(key, r.id());
        if (existingId != null) {
            HelmBundleRecord existing = records.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(r.payloadSha256())) {
                    throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
                }
                return existing;
            }
        }
        records.put(r.id(), r);
        return r;
    }

    public Optional<HelmBundleRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            return findByIdemJdbc(tenantId, idempotencyKey);
        }
        String id = idempotencyIndex.get(tenantId + "|" + idempotencyKey);
        return id == null ? Optional.empty() : Optional.ofNullable(records.get(id));
    }

    public Optional<HelmBundleRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        HelmBundleRecord r = records.get(id);
        return (r == null || !r.tenantId().equals(tenantId)) ? Optional.empty() : Optional.of(r);
    }

    public List<HelmBundleRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listJdbc(tenantId);
        }
        return records.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(HelmBundleRecord::createdAt).reversed())
                .toList();
    }

    public HelmBundleRecord updateStatusOptimistic(
            String tenantId, String id, long expectedVersion, String status, Instant updatedAt) {
        if (dataSource != null) {
            return updateJdbc(tenantId, id, expectedVersion, status, updatedAt);
        }
        HelmBundleRecord updated =
                records.computeIfPresent(
                        id,
                        (k, existing) -> {
                            if (!existing.tenantId().equals(tenantId)) {
                                return existing;
                            }
                            if (existing.version() != expectedVersion) {
                                throw new IllegalStateException(VERSION_CONFLICT);
                            }
                            return new HelmBundleRecord(
                                    existing.id(),
                                    existing.tenantId(),
                                    existing.idempotencyKey(),
                                    existing.releaseName(),
                                    existing.chartVersion(),
                                    existing.imageDigest(),
                                    existing.airGapped(),
                                    existing.registryMirror(),
                                    existing.bundleSha256(),
                                    status,
                                    existing.payloadSha256(),
                                    existing.version() + 1,
                                    existing.createdBy(),
                                    existing.createdAt(),
                                    updatedAt);
                        });
        if (updated == null || !updated.tenantId().equals(tenantId)) {
            throw new IllegalArgumentException("NOT_FOUND");
        }
        return updated;
    }

    public boolean delete(String tenantId, String id) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "DELETE FROM rj_stirling_pdf_helm_bundles_f31 WHERE id = ? AND tenant_id = ?")) {
                ps.setString(1, id);
                ps.setString(2, tenantId);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_DELETE_FAILED", e);
            }
        }
        HelmBundleRecord existing = records.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        records.remove(id);
        idempotencyIndex.remove(tenantId + "|" + existing.idempotencyKey());
        return true;
    }

    public void appendUsage(UsageLedgerRecord u) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO rj_stirling_pdf_helm_usage_f31 (ledger_id, tenant_id, bundle_id, action, units, actor, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, u.ledgerId());
                ps.setString(2, u.tenantId());
                ps.setString(3, u.bundleId());
                ps.setString(4, u.action());
                ps.setInt(5, u.units());
                ps.setString(6, u.actor());
                ps.setTimestamp(7, Timestamp.from(u.recordedAt()));
                ps.executeUpdate();
                return;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_INSERT_FAILED", e);
            }
        }
        usageLedger.add(u);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        if (dataSource != null) {
            List<UsageLedgerRecord> out = new ArrayList<>();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT ledger_id, tenant_id, bundle_id, action, units, actor, recorded_at FROM rj_stirling_pdf_helm_usage_f31 WHERE tenant_id = ? ORDER BY recorded_at DESC")) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(
                                new UsageLedgerRecord(
                                        rs.getString("ledger_id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("bundle_id"),
                                        rs.getString("action"),
                                        rs.getInt("units"),
                                        rs.getString("actor"),
                                        rs.getTimestamp("recorded_at").toInstant()));
                    }
                }
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_QUERY_FAILED", e);
            }
        }
        return usageLedger.stream()
                .filter(u -> u.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    private HelmBundleRecord saveJdbc(HelmBundleRecord r) {
        Optional<HelmBundleRecord> ex = findByIdemJdbc(r.tenantId(), r.idempotencyKey());
        if (ex.isPresent()) {
            if (!ex.get().payloadSha256().equals(r.payloadSha256())) {
                throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
            }
            return ex.get();
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_helm_bundles_f31 (id, tenant_id, idempotency_key, release_name, chart_version, image_digest, air_gapped, registry_mirror, bundle_sha256, status, payload_sha256, version, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, r.id());
            ps.setString(2, r.tenantId());
            ps.setString(3, r.idempotencyKey());
            ps.setString(4, r.releaseName());
            ps.setString(5, r.chartVersion());
            ps.setString(6, r.imageDigest());
            ps.setBoolean(7, r.airGapped());
            ps.setString(8, r.registryMirror());
            ps.setString(9, r.bundleSha256());
            ps.setString(10, r.status());
            ps.setString(11, r.payloadSha256());
            ps.setLong(12, r.version());
            ps.setString(13, r.createdBy());
            ps.setTimestamp(14, Timestamp.from(r.createdAt()));
            ps.setTimestamp(15, Timestamp.from(r.updatedAt()));
            ps.executeUpdate();
            return r;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_INSERT_FAILED", e);
        }
    }

    private Optional<HelmBundleRecord> findByIdemJdbc(String tenantId, String idem) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "SELECT * FROM rj_stirling_pdf_helm_bundles_f31 WHERE tenant_id = ? AND idempotency_key = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, idem);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private Optional<HelmBundleRecord> findByIdJdbc(String tenantId, String id) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "SELECT * FROM rj_stirling_pdf_helm_bundles_f31 WHERE tenant_id = ? AND id = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private List<HelmBundleRecord> listJdbc(String tenantId) {
        List<HelmBundleRecord> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "SELECT * FROM rj_stirling_pdf_helm_bundles_f31 WHERE tenant_id = ? ORDER BY created_at DESC")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_LIST_FAILED", e);
        }
    }

    private HelmBundleRecord updateJdbc(
            String tenantId, String id, long expectedVersion, String status, Instant updatedAt) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement(
                                "UPDATE rj_stirling_pdf_helm_bundles_f31 SET status = ?, version = version + 1, updated_at = ? WHERE id = ? AND tenant_id = ? AND version = ?")) {
            ps.setString(1, status);
            ps.setTimestamp(2, Timestamp.from(updatedAt));
            ps.setString(3, id);
            ps.setString(4, tenantId);
            ps.setLong(5, expectedVersion);
            if (ps.executeUpdate() == 0) {
                if (findByIdJdbc(tenantId, id).isEmpty()) {
                    throw new IllegalArgumentException("NOT_FOUND");
                }
                throw new IllegalStateException(VERSION_CONFLICT);
            }
            return findByIdJdbc(tenantId, id).orElseThrow();
        } catch (SQLException e) {
            throw new IllegalStateException("DB_UPDATE_FAILED", e);
        }
    }

    private HelmBundleRecord map(ResultSet rs) throws SQLException {
        return new HelmBundleRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("release_name"),
                rs.getString("chart_version"),
                rs.getString("image_digest"),
                rs.getBoolean("air_gapped"),
                rs.getString("registry_mirror"),
                rs.getString("bundle_sha256"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
