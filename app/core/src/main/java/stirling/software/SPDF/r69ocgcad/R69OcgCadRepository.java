package stirling.software.SPDF.r69ocgcad;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.OcgLayerRecord;
import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.UsageEntry;
import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.UsageSummaryResponse;

/** JDBC DataSource repository for R43-F69 Vector-to-CAD / Layer (OCG) Manager. */
@Repository
public class R69OcgCadRepository {

    private static final String TABLE = "rj_stirling_pdf_ocg_layers_f69";
    private static final String USAGE_TABLE = "rj_stirling_pdf_ocg_layer_usage_f69";

    private final DataSource dataSource;

    @Autowired
    public R69OcgCadRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public OcgLayerRecord insert(OcgLayerRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, blueprint_name, export_format,"
                        + " layer_count, preserve_scale_units, flatten_hidden_layers,"
                        + " ocg_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.blueprintName());
            ps.setString(5, record.exportFormat());
            ps.setInt(6, record.layerCount());
            ps.setBoolean(7, record.preserveScaleUnits());
            ps.setBoolean(8, record.flattenHiddenLayers());
            ps.setString(9, record.ocgHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert OCG layer record", ex);
        }
    }

    public Optional<OcgLayerRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, blueprint_name, export_format,"
                        + " layer_count, preserve_scale_units, flatten_hidden_layers,"
                        + " ocg_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find OCG layer record", ex);
        }
    }

    public Optional<OcgLayerRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, blueprint_name, export_format,"
                        + " layer_count, preserve_scale_units, flatten_hidden_layers,"
                        + " ocg_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to find OCG layer record by idempotency key", ex);
        }
    }

    public List<OcgLayerRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, blueprint_name, export_format,"
                        + " layer_count, preserve_scale_units, flatten_hidden_layers,"
                        + " ocg_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at FROM "
                        + TABLE
                        + " WHERE tenant_id = ?"
                        + (hasStatus ? " AND status = ?" : "")
                        + " ORDER BY updated_at DESC LIMIT ? OFFSET ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter.trim().toUpperCase());
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            List<OcgLayerRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list OCG layer records", ex);
        }
    }

    public Optional<OcgLayerRecord> updateWithOptimisticLock(
            OcgLayerRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET blueprint_name = ?, layer_count = ?, preserve_scale_units = ?,"
                        + " flatten_hidden_layers = ?, ocg_hmac = ?, status = ?,"
                        + " payload_sha256 = ?, version = ?, updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.blueprintName());
            ps.setInt(2, updated.layerCount());
            ps.setBoolean(3, updated.preserveScaleUnits());
            ps.setBoolean(4, updated.flattenHiddenLayers());
            ps.setString(5, updated.ocgHmac());
            ps.setString(6, updated.status());
            ps.setString(7, updated.payloadSha256());
            ps.setLong(8, updated.version());
            ps.setTimestamp(9, Timestamp.from(updated.updatedAt()));
            ps.setString(10, updated.tenantId());
            ps.setString(11, updated.id());
            ps.setLong(12, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update OCG layer record", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete OCG layer record", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, layer_id, operation, actor_id, idempotency_key,"
                        + " layer_count, http_status, event_type, correlation_id,"
                        + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.layerId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.layerCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record OCG layer usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt, SUM(layer_count) AS layers FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, layer_id, operation, actor_id, idempotency_key,"
                        + " layer_count, http_status, event_type, correlation_id,"
                        + " created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long totalLayers = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
                        totalLayers += rs.getLong("layers");
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(recentSql)) {
                ps.setString(1, tenantId);
                ps.setInt(2, Math.max(1, Math.min(recentLimit, 100)));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        recent.add(
                                new UsageEntry(
                                        rs.getString("id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("layer_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("layer_count"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            return new UsageSummaryResponse(tenantId, total, byOp, totalLayers, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize OCG layer usage", ex);
        }
    }

    private static OcgLayerRecord mapRecord(ResultSet rs) throws SQLException {
        return new OcgLayerRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("blueprint_name"),
                rs.getString("export_format"),
                rs.getInt("layer_count"),
                rs.getBoolean("preserve_scale_units"),
                rs.getBoolean("flatten_hidden_layers"),
                rs.getString("ocg_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
