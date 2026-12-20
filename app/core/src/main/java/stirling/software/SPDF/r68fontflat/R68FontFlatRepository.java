package stirling.software.SPDF.r68fontflat;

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

import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FlattenStrategy;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatException;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatProfileRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatUsageRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.ProfileStatus;

/**
 * Pure JDBC repository backed by a real {@link DataSource} for R43-F68 font flattener profiles and
 * usage audit records. No in-memory map fallback is permitted.
 */
@Repository
public class R68FontFlatRepository {

    private static final String BASE_PROFILE_SELECT =
            "SELECT id, tenant_id, idempotency_key, profile_name, flatten_strategy, "
                    + "subset_threshold_pct, preserve_cjk_cid, strip_unused_glyphs, font_hmac, "
                    + "status, payload_sha256, version, created_by, created_at, updated_at "
                    + "FROM rj_stirling_pdf_font_flatteners_f68 ";

    private final DataSource dataSource;

    @Autowired
    public R68FontFlatRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public FontFlatProfileRecord insertProfile(FontFlatProfileRecord record) {
        final String sql =
                "INSERT INTO rj_stirling_pdf_font_flatteners_f68 ("
                        + "id, tenant_id, idempotency_key, profile_name, flatten_strategy, "
                        + "subset_threshold_pct, preserve_cjk_cid, strip_unused_glyphs, font_hmac, "
                        + "status, payload_sha256, version, created_by, created_at, updated_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.profileName());
            ps.setString(5, record.flattenStrategy().name());
            ps.setInt(6, record.subsetThresholdPct());
            ps.setBoolean(7, record.preserveCjkCid());
            ps.setBoolean(8, record.stripUnusedGlyphs());
            ps.setString(9, record.fontHmac());
            ps.setString(10, record.status().name());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            if (isUniqueConstraintViolation(ex)) {
                throw new FontFlatException(
                        409,
                        "DUPLICATE_IDEMPOTENCY_KEY",
                        "A font flattener profile already exists for this tenant and idempotency"
                                + " key",
                        ex);
            }
            throw new FontFlatException(
                    500, "DB_INSERT_FAILED", "Failed to persist font flattener profile", ex);
        }
    }

    public Optional<FontFlatProfileRecord> findById(String tenantId, String profileId) {
        final String sql = BASE_PROFILE_SELECT + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, profileId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapProfile(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500, "DB_READ_FAILED", "Failed to read font flattener profile by id", ex);
        }
    }

    public Optional<FontFlatProfileRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        final String sql = BASE_PROFILE_SELECT + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapProfile(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500,
                    "DB_READ_FAILED",
                    "Failed to read font flattener profile by idempotency key",
                    ex);
        }
    }

    public List<FontFlatProfileRecord> listProfiles(
            String tenantId,
            ProfileStatus statusFilter,
            FlattenStrategy strategyFilter,
            int limit) {
        StringBuilder sql = new StringBuilder(BASE_PROFILE_SELECT).append("WHERE tenant_id = ? ");
        if (statusFilter != null) {
            sql.append("AND status = ? ");
        }
        if (strategyFilter != null) {
            sql.append("AND flatten_strategy = ? ");
        }
        sql.append("ORDER BY updated_at DESC, id ASC LIMIT ?");

        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (statusFilter != null) {
                ps.setString(idx++, statusFilter.name());
            }
            if (strategyFilter != null) {
                ps.setString(idx++, strategyFilter.name());
            }
            ps.setInt(idx, limit);

            List<FontFlatProfileRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapProfile(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500, "DB_LIST_FAILED", "Failed to list font flattener profiles", ex);
        }
    }

    public boolean updateProfileOptimistic(FontFlatProfileRecord updated, long expectedVersion) {
        final String sql =
                "UPDATE rj_stirling_pdf_font_flatteners_f68 SET "
                        + "profile_name = ?, flatten_strategy = ?, subset_threshold_pct = ?, "
                        + "preserve_cjk_cid = ?, strip_unused_glyphs = ?, font_hmac = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.profileName());
            ps.setString(2, updated.flattenStrategy().name());
            ps.setInt(3, updated.subsetThresholdPct());
            ps.setBoolean(4, updated.preserveCjkCid());
            ps.setBoolean(5, updated.stripUnusedGlyphs());
            ps.setString(6, updated.fontHmac());
            ps.setString(7, updated.status().name());
            ps.setString(8, updated.payloadSha256());
            ps.setLong(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setLong(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500, "DB_UPDATE_FAILED", "Failed to update font flattener profile", ex);
        }
    }

    public boolean deleteProfile(String tenantId, String profileId) {
        final String sql =
                "DELETE FROM rj_stirling_pdf_font_flatteners_f68 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, profileId);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500, "DB_DELETE_FAILED", "Failed to delete font flattener profile", ex);
        }
    }

    public void insertUsage(FontFlatUsageRecord usage) {
        final String sql =
                "INSERT INTO rj_stirling_pdf_font_flattener_usage_f68 ("
                        + "id, tenant_id, profile_id, operation, actor_id, idempotency_key, "
                        + "subset_threshold_pct, http_status, event_type, correlation_id, "
                        + "created_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.profileId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            if (usage.subsetThresholdPct() == null) {
                ps.setNull(7, Types.INTEGER);
            } else {
                ps.setInt(7, usage.subsetThresholdPct());
            }
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500,
                    "DB_USAGE_INSERT_FAILED",
                    "Failed to persist font flattener usage audit record",
                    ex);
        }
    }

    public List<FontFlatUsageRecord> listUsageByProfile(
            String tenantId, String profileId, int limit) {
        final String sql =
                "SELECT id, tenant_id, profile_id, operation, actor_id, idempotency_key, "
                        + "subset_threshold_pct, http_status, event_type, correlation_id, "
                        + "created_at "
                        + "FROM rj_stirling_pdf_font_flattener_usage_f68 "
                        + "WHERE tenant_id = ? AND profile_id = ? "
                        + "ORDER BY created_at DESC, id ASC LIMIT ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, profileId);
            ps.setInt(3, limit);
            List<FontFlatUsageRecord> items = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer pct =
                            rs.getObject("subset_threshold_pct") == null
                                    ? null
                                    : rs.getInt("subset_threshold_pct");
                    items.add(
                            new FontFlatUsageRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("profile_id"),
                                    rs.getString("operation"),
                                    rs.getString("actor_id"),
                                    rs.getString("idempotency_key"),
                                    pct,
                                    rs.getInt("http_status"),
                                    rs.getString("event_type"),
                                    rs.getString("correlation_id"),
                                    toInstant(rs.getTimestamp("created_at"))));
                }
            }
            return items;
        } catch (SQLException ex) {
            throw new FontFlatException(
                    500, "DB_USAGE_LIST_FAILED", "Failed to list font flattener usage records", ex);
        }
    }

    private static FontFlatProfileRecord mapProfile(ResultSet rs) throws SQLException {
        return new FontFlatProfileRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("profile_name"),
                FlattenStrategy.valueOf(rs.getString("flatten_strategy")),
                rs.getInt("subset_threshold_pct"),
                rs.getBoolean("preserve_cjk_cid"),
                rs.getBoolean("strip_unused_glyphs"),
                rs.getString("font_hmac"),
                ProfileStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        return "23505".equals(state) || (state != null && state.startsWith("23"));
    }
}
