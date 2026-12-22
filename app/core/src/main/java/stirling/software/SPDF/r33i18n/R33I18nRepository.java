package stirling.software.SPDF.r33i18n;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r33i18n.R33I18nModels.I18nCompliancePack;
import stirling.software.SPDF.r33i18n.R33I18nModels.UsageEntry;

/**
 * JDBC repository for {@code rj_stirling_pdf_i18n_compliance_packs_f33} and the immutable {@code
 * rj_stirling_pdf_i18n_compliance_usage_f33} ledger using standard {@link DataSource} and prepared
 * statements.
 */
@Repository
public class R33I18nRepository {

    private static final String TABLE_PACKS = "rj_stirling_pdf_i18n_compliance_packs_f33";
    private static final String TABLE_USAGE = "rj_stirling_pdf_i18n_compliance_usage_f33";

    private final DataSource dataSource;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);

    // Fallback storage used only when no DataSource bean is configured in standalone minimal mode.
    private final Map<String, I18nCompliancePack> fallbackPacks = new ConcurrentHashMap<>();
    private final List<UsageEntry> fallbackUsage = new CopyOnWriteArrayList<>();

    @Autowired
    public R33I18nRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public Optional<I18nCompliancePack> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource == null) {
            return fallbackPacks.values().stream()
                    .filter(
                            p ->
                                    p.tenantId().equals(tenantId)
                                            && p.idempotencyKey().equals(idempotencyKey))
                    .findFirst();
        }
        ensureSchema();
        String sql =
                "SELECT id, tenant_id, idempotency_key, locale, direction, compliance_regime, "
                        + "residency_region, retention_days, bundle_sha256, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_PACKS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPack(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query pack by idempotency key", ex);
        }
    }

    public Optional<I18nCompliancePack> findById(String tenantId, String id) {
        if (dataSource == null) {
            I18nCompliancePack pack = fallbackPacks.get(id);
            if (pack == null
                    || !pack.tenantId().equals(tenantId)
                    || "DELETED".equals(pack.status())) {
                return Optional.empty();
            }
            return Optional.of(pack);
        }
        ensureSchema();
        String sql =
                "SELECT id, tenant_id, idempotency_key, locale, direction, compliance_regime, "
                        + "residency_region, retention_days, bundle_sha256, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM "
                        + TABLE_PACKS
                        + " WHERE tenant_id = ? AND id = ? AND status <> 'DELETED'";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPack(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query pack by id", ex);
        }
    }

    public List<I18nCompliancePack> listByTenant(
            String tenantId,
            String localeFilter,
            String regimeFilter,
            String statusFilter,
            int limit,
            int offset) {
        if (dataSource == null) {
            return fallbackPacks.values().stream()
                    .filter(p -> p.tenantId().equals(tenantId))
                    .filter(p -> !"DELETED".equals(p.status()))
                    .filter(
                            p ->
                                    localeFilter == null
                                            || localeFilter.isBlank()
                                            || p.locale().equalsIgnoreCase(localeFilter.trim()))
                    .filter(
                            p ->
                                    regimeFilter == null
                                            || regimeFilter.isBlank()
                                            || p.complianceRegime()
                                                    .equalsIgnoreCase(regimeFilter.trim()))
                    .filter(
                            p ->
                                    statusFilter == null
                                            || statusFilter.isBlank()
                                            || p.status().equalsIgnoreCase(statusFilter.trim()))
                    .sorted(Comparator.comparing(I18nCompliancePack::createdAt).reversed())
                    .skip(Math.max(0, offset))
                    .limit(Math.max(1, limit))
                    .toList();
        }
        ensureSchema();
        StringBuilder sql =
                new StringBuilder(
                        "SELECT id, tenant_id, idempotency_key, locale, direction, "
                                + "compliance_regime, residency_region, retention_days, "
                                + "bundle_sha256, status, payload_sha256, version, created_by, "
                                + "created_at, updated_at FROM "
                                + TABLE_PACKS
                                + " WHERE tenant_id = ? AND status <> 'DELETED'");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        if (localeFilter != null && !localeFilter.isBlank()) {
            sql.append(" AND LOWER(locale) = LOWER(?)");
            params.add(localeFilter.trim());
        }
        if (regimeFilter != null && !regimeFilter.isBlank()) {
            sql.append(" AND UPPER(compliance_regime) = UPPER(?)");
            params.add(regimeFilter.trim());
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND UPPER(status) = UPPER(?)");
            params.add(statusFilter.trim());
        }
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        params.add(Math.max(1, limit));
        params.add(Math.max(0, offset));

        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                Object param = params.get(i);
                if (param instanceof Integer intVal) {
                    ps.setInt(i + 1, intVal);
                } else {
                    ps.setString(i + 1, param.toString());
                }
            }
            List<I18nCompliancePack> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapPack(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list i18n compliance packs", ex);
        }
    }

    public I18nCompliancePack insertPack(I18nCompliancePack pack) {
        if (dataSource == null) {
            fallbackPacks.put(pack.id(), pack);
            return pack;
        }
        ensureSchema();
        String sql =
                "INSERT INTO "
                        + TABLE_PACKS
                        + " (id, tenant_id, idempotency_key, locale, direction, compliance_regime, "
                        + "residency_region, retention_days, bundle_sha256, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pack.id());
            ps.setString(2, pack.tenantId());
            ps.setString(3, pack.idempotencyKey());
            ps.setString(4, pack.locale());
            ps.setString(5, pack.direction());
            ps.setString(6, pack.complianceRegime());
            ps.setString(7, pack.residencyRegion());
            ps.setInt(8, pack.retentionDays());
            ps.setString(9, pack.bundleSha256());
            ps.setString(10, pack.status());
            ps.setString(11, pack.payloadSha256());
            ps.setLong(12, pack.version());
            ps.setString(13, pack.createdBy());
            ps.setTimestamp(14, Timestamp.from(pack.createdAt()));
            ps.setTimestamp(15, Timestamp.from(pack.updatedAt()));
            ps.executeUpdate();
            return pack;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert i18n compliance pack", ex);
        }
    }

    public Optional<I18nCompliancePack> updatePackOptimistic(
            I18nCompliancePack updated, long expectedVersion) {
        if (dataSource == null) {
            I18nCompliancePack current = fallbackPacks.get(updated.id());
            if (current == null
                    || !current.tenantId().equals(updated.tenantId())
                    || "DELETED".equals(current.status())
                    || current.version() != expectedVersion) {
                return Optional.empty();
            }
            fallbackPacks.put(updated.id(), updated);
            return Optional.of(updated);
        }
        ensureSchema();
        String sql =
                "UPDATE "
                        + TABLE_PACKS
                        + " SET locale = ?, direction = ?, compliance_regime = ?, "
                        + "residency_region = ?, retention_days = ?, bundle_sha256 = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ? AND status <> 'DELETED'";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.locale());
            ps.setString(2, updated.direction());
            ps.setString(3, updated.complianceRegime());
            ps.setString(4, updated.residencyRegion());
            ps.setInt(5, updated.retentionDays());
            ps.setString(6, updated.bundleSha256());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setLong(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.id());
            ps.setString(12, updated.tenantId());
            ps.setLong(13, expectedVersion);
            int affected = ps.executeUpdate();
            return affected > 0 ? Optional.of(updated) : Optional.empty();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update i18n compliance pack", ex);
        }
    }

    public boolean softDeletePack(String tenantId, String id, Instant updatedAt) {
        if (dataSource == null) {
            I18nCompliancePack existing = fallbackPacks.get(id);
            if (existing == null
                    || !existing.tenantId().equals(tenantId)
                    || "DELETED".equals(existing.status())) {
                return false;
            }
            fallbackPacks.put(
                    id,
                    new I18nCompliancePack(
                            existing.id(),
                            existing.tenantId(),
                            existing.idempotencyKey(),
                            existing.locale(),
                            existing.direction(),
                            existing.complianceRegime(),
                            existing.residencyRegion(),
                            existing.retentionDays(),
                            existing.bundleSha256(),
                            "DELETED",
                            existing.payloadSha256(),
                            existing.version() + 1,
                            existing.createdBy(),
                            existing.createdAt(),
                            updatedAt));
            return true;
        }
        ensureSchema();
        String sql =
                "UPDATE "
                        + TABLE_PACKS
                        + " SET status = 'DELETED', version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND status <> 'DELETED'";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(updatedAt));
            ps.setString(2, id);
            ps.setString(3, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to soft-delete i18n compliance pack", ex);
        }
    }

    public UsageEntry appendUsage(UsageEntry entry) {
        if (dataSource == null) {
            fallbackUsage.add(entry);
            return entry;
        }
        ensureSchema();
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, pack_id, operation, actor_id, locale, "
                        + "compliance_regime, units, event_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.packId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.locale());
            ps.setString(7, entry.complianceRegime());
            ps.setInt(8, entry.units());
            ps.setString(9, entry.eventId());
            ps.setTimestamp(10, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
            return entry;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append usage ledger entry", ex);
        }
    }

    public List<UsageEntry> listUsage(String tenantId, int limit) {
        if (dataSource == null) {
            return fallbackUsage.stream()
                    .filter(u -> u.tenantId().equals(tenantId))
                    .sorted(Comparator.comparing(UsageEntry::createdAt).reversed())
                    .limit(Math.max(1, limit))
                    .toList();
        }
        ensureSchema();
        String sql =
                "SELECT id, tenant_id, pack_id, operation, actor_id, locale, compliance_regime, "
                        + "units, event_id, created_at FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, Math.max(1, limit));
            List<UsageEntry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(mapUsage(rs));
                }
            }
            return entries;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query usage ledger", ex);
        }
    }

    private void ensureSchema() {
        if (schemaInitialized.get() || dataSource == null) {
            return;
        }
        synchronized (schemaInitialized) {
            if (schemaInitialized.get()) {
                return;
            }
            try (Connection conn = dataSource.getConnection();
                    Statement st = conn.createStatement()) {
                st.execute(
                        "CREATE TABLE IF NOT EXISTS "
                                + TABLE_PACKS
                                + " ("
                                + "id VARCHAR(64) PRIMARY KEY, "
                                + "tenant_id VARCHAR(128) NOT NULL, "
                                + "idempotency_key VARCHAR(255) NOT NULL, "
                                + "locale VARCHAR(32) NOT NULL, "
                                + "direction VARCHAR(8) NOT NULL, "
                                + "compliance_regime VARCHAR(32) NOT NULL, "
                                + "residency_region VARCHAR(64) NOT NULL, "
                                + "retention_days INTEGER NOT NULL, "
                                + "bundle_sha256 VARCHAR(64) NOT NULL, "
                                + "status VARCHAR(32) NOT NULL, "
                                + "payload_sha256 VARCHAR(64) NOT NULL, "
                                + "version BIGINT NOT NULL DEFAULT 1, "
                                + "created_by VARCHAR(128) NOT NULL, "
                                + "created_at TIMESTAMP NOT NULL, "
                                + "updated_at TIMESTAMP NOT NULL, "
                                + "CONSTRAINT uq_r33_i18n_packs_tenant_idem "
                                + "UNIQUE (tenant_id, idempotency_key)"
                                + ")");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS "
                                + TABLE_USAGE
                                + " ("
                                + "id VARCHAR(64) PRIMARY KEY, "
                                + "tenant_id VARCHAR(128) NOT NULL, "
                                + "pack_id VARCHAR(64), "
                                + "operation VARCHAR(64) NOT NULL, "
                                + "actor_id VARCHAR(128) NOT NULL, "
                                + "locale VARCHAR(32), "
                                + "compliance_regime VARCHAR(32), "
                                + "units INTEGER NOT NULL DEFAULT 1, "
                                + "event_id VARCHAR(64) NOT NULL, "
                                + "created_at TIMESTAMP NOT NULL"
                                + ")");
                schemaInitialized.set(true);
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to initialize R33 i18n schema", ex);
            }
        }
    }

    private static I18nCompliancePack mapPack(ResultSet rs) throws SQLException {
        return new I18nCompliancePack(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("locale"),
                rs.getString("direction"),
                rs.getString("compliance_regime"),
                rs.getString("residency_region"),
                rs.getInt("retention_days"),
                rs.getString("bundle_sha256"),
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
                rs.getString("pack_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("locale"),
                rs.getString("compliance_regime"),
                rs.getInt("units"),
                rs.getString("event_id"),
                rs.getTimestamp("created_at").toInstant());
    }
}
