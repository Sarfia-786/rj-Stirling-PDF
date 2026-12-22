package stirling.software.SPDF.r67emlpack;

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

import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackException;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackUsageRecord;

/**
 * Real JDBC repository backed exclusively by the injected {@link DataSource}. Zero in-memory
 * fallback maps.
 */
@Repository
public class R67EmlPackRepository {

    private final DataSource dataSource;

    @Autowired
    public R67EmlPackRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public EmlPackRecord insertPack(EmlPackRecord record) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_eml_packs_f67 (
                    id, tenant_id, idempotency_key, pack_name, source_format,
                    attachment_count, embed_attachments_as_pdfa3, strip_tracking_pixels,
                    pack_hmac, status, payload_sha256, version, created_by,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.packName());
            ps.setString(5, record.sourceFormat());
            ps.setInt(6, record.attachmentCount());
            ps.setBoolean(7, record.embedAttachmentsAsPdfa3());
            ps.setBoolean(8, record.stripTrackingPixels());
            ps.setString(9, record.packHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw translateSqlException("insertPack", ex);
        }
    }

    public Optional<EmlPackRecord> findById(String tenantId, String packId) {
        String sql =
                """
                SELECT id, tenant_id, idempotency_key, pack_name, source_format,
                       attachment_count, embed_attachments_as_pdfa3, strip_tracking_pixels,
                       pack_hmac, status, payload_sha256, version, created_by,
                       created_at, updated_at
                FROM rj_stirling_pdf_eml_packs_f67
                WHERE tenant_id = ? AND id = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, packId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapPackRow(rs));
            }
        } catch (SQLException ex) {
            throw translateSqlException("findById", ex);
        }
    }

    public Optional<EmlPackRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                """
                SELECT id, tenant_id, idempotency_key, pack_name, source_format,
                       attachment_count, embed_attachments_as_pdfa3, strip_tracking_pixels,
                       pack_hmac, status, payload_sha256, version, created_by,
                       created_at, updated_at
                FROM rj_stirling_pdf_eml_packs_f67
                WHERE tenant_id = ? AND idempotency_key = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapPackRow(rs));
            }
        } catch (SQLException ex) {
            throw translateSqlException("findByIdempotencyKey", ex);
        }
    }

    public List<EmlPackRecord> listByTenant(String tenantId, String statusFilter, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        boolean filterStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                filterStatus
                        ? """
                          SELECT id, tenant_id, idempotency_key, pack_name, source_format,
                                 attachment_count, embed_attachments_as_pdfa3, strip_tracking_pixels,
                                 pack_hmac, status, payload_sha256, version, created_by,
                                 created_at, updated_at
                          FROM rj_stirling_pdf_eml_packs_f67
                          WHERE tenant_id = ? AND status = ?
                          ORDER BY created_at DESC, id DESC
                          LIMIT ?
                          """
                        : """
                          SELECT id, tenant_id, idempotency_key, pack_name, source_format,
                                 attachment_count, embed_attachments_as_pdfa3, strip_tracking_pixels,
                                 pack_hmac, status, payload_sha256, version, created_by,
                                 created_at, updated_at
                          FROM rj_stirling_pdf_eml_packs_f67
                          WHERE tenant_id = ?
                          ORDER BY created_at DESC, id DESC
                          LIMIT ?
                          """;
        List<EmlPackRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            if (filterStatus) {
                ps.setString(2, statusFilter);
                ps.setInt(3, boundedLimit);
            } else {
                ps.setInt(2, boundedLimit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapPackRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("listByTenant", ex);
        }
    }

    public boolean updatePackOptimistic(EmlPackRecord updated, long expectedVersion) {
        String sql =
                """
                UPDATE rj_stirling_pdf_eml_packs_f67
                SET pack_name = ?,
                    source_format = ?,
                    attachment_count = ?,
                    embed_attachments_as_pdfa3 = ?,
                    strip_tracking_pixels = ?,
                    pack_hmac = ?,
                    status = ?,
                    payload_sha256 = ?,
                    version = ?,
                    updated_at = ?
                WHERE tenant_id = ? AND id = ? AND version = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.packName());
            ps.setString(2, updated.sourceFormat());
            ps.setInt(3, updated.attachmentCount());
            ps.setBoolean(4, updated.embedAttachmentsAsPdfa3());
            ps.setBoolean(5, updated.stripTrackingPixels());
            ps.setString(6, updated.packHmac());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setLong(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setLong(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("updatePackOptimistic", ex);
        }
    }

    public boolean deletePack(String tenantId, String packId) {
        String sql =
                """
                DELETE FROM rj_stirling_pdf_eml_packs_f67
                WHERE tenant_id = ? AND id = ?
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, packId);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("deletePack", ex);
        }
    }

    public EmlPackUsageRecord insertUsage(EmlPackUsageRecord usage) {
        String sql =
                """
                INSERT INTO rj_stirling_pdf_eml_pack_usage_f67 (
                    id, tenant_id, pack_id, operation, actor_id, idempotency_key,
                    attachment_count, http_status, event_type, correlation_id, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.packId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.attachmentCount());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("insertUsage", ex);
        }
    }

    public List<EmlPackUsageRecord> listUsageByPack(String tenantId, String packId) {
        String sql =
                """
                SELECT id, tenant_id, pack_id, operation, actor_id, idempotency_key,
                       attachment_count, http_status, event_type, correlation_id, created_at
                FROM rj_stirling_pdf_eml_pack_usage_f67
                WHERE tenant_id = ? AND pack_id = ?
                ORDER BY created_at DESC, id DESC
                """;
        List<EmlPackUsageRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, packId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsageRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("listUsageByPack", ex);
        }
    }

    private static EmlPackRecord mapPackRow(ResultSet rs) throws SQLException {
        return new EmlPackRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("pack_name"),
                rs.getString("source_format"),
                rs.getInt("attachment_count"),
                rs.getBoolean("embed_attachments_as_pdfa3"),
                rs.getBoolean("strip_tracking_pixels"),
                rs.getString("pack_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static EmlPackUsageRecord mapUsageRow(ResultSet rs) throws SQLException {
        return new EmlPackUsageRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("pack_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("attachment_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static EmlPackException translateSqlException(String operation, SQLException ex) {
        String state = ex.getSQLState();
        if (state != null && state.startsWith("23")) {
            return new EmlPackException(
                    409,
                    "SQL_CONSTRAINT_VIOLATION",
                    "Constraint violation during " + operation + ": " + ex.getMessage(),
                    ex);
        }
        return new EmlPackException(
                500,
                "DATABASE_ERROR",
                "Database error during " + operation + ": " + ex.getMessage(),
                ex);
    }
}
