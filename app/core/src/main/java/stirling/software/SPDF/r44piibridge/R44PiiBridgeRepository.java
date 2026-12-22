package stirling.software.SPDF.r44piibridge;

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

import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeException;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeRecord;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeStatus;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.DetectorProfile;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UsageLedgerEntry;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** JDBC repository backed exclusively by DataSource for R43-F44 tables. */
@Repository
public class R44PiiBridgeRepository {

    private static final String TABLE_BRIDGES = "rj_stirling_pdf_pii_redaction_bridges_f44";
    private static final String TABLE_USAGE = "rj_stirling_pdf_pii_redaction_usage_f44";

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    @Autowired
    public R44PiiBridgeRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public BridgeRecord insertBridge(BridgeRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_BRIDGES
                        + " (id, tenant_id, idempotency_key, source_ocr_job_id, detector_profile,"
                        + " confidence_threshold_pct, entity_types_json, auto_rasterize,"
                        + " audit_hmac, status, payload_sha256, version, created_by, created_at,"
                        + " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String entityTypesJson = serializeEntityTypes(record.entityTypes());
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.sourceOcrJobId());
            ps.setString(5, record.detectorProfile().name());
            ps.setInt(6, record.confidenceThresholdPct());
            ps.setString(7, entityTypesJson);
            ps.setBoolean(8, record.autoRasterize());
            ps.setString(9, record.auditHmac());
            ps.setString(10, record.status().name());
            ps.setString(11, record.payloadSha256());
            ps.setInt(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw translateSqlException("insertBridge", ex);
        }
    }

    public Optional<BridgeRecord> findByIdAndTenant(String id, String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, source_ocr_job_id, detector_profile,"
                        + " confidence_threshold_pct, entity_types_json, auto_rasterize,"
                        + " audit_hmac, status, payload_sha256, version, created_by, created_at,"
                        + " updated_at FROM "
                        + TABLE_BRIDGES
                        + " WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapBridge(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("findByIdAndTenant", ex);
        }
    }

    public Optional<BridgeRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, source_ocr_job_id, detector_profile,"
                        + " confidence_threshold_pct, entity_types_json, auto_rasterize,"
                        + " audit_hmac, status, payload_sha256, version, created_by, created_at,"
                        + " updated_at FROM "
                        + TABLE_BRIDGES
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapBridge(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("findByTenantAndIdempotencyKey", ex);
        }
    }

    public List<BridgeRecord> listByTenant(String tenantId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String sql =
                "SELECT id, tenant_id, idempotency_key, source_ocr_job_id, detector_profile,"
                        + " confidence_threshold_pct, entity_types_json, auto_rasterize,"
                        + " audit_hmac, status, payload_sha256, version, created_by, created_at,"
                        + " updated_at FROM "
                        + TABLE_BRIDGES
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        List<BridgeRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapBridge(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("listByTenant", ex);
        }
    }

    public boolean updateBridgeWithOptimisticLock(BridgeRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_BRIDGES
                        + " SET detector_profile = ?, confidence_threshold_pct = ?,"
                        + " entity_types_json = ?, auto_rasterize = ?, audit_hmac = ?, status = ?,"
                        + " payload_sha256 = ?, version = ?, updated_at = ?"
                        + " WHERE id = ? AND tenant_id = ? AND version = ?";
        String entityTypesJson = serializeEntityTypes(updated.entityTypes());
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.detectorProfile().name());
            ps.setInt(2, updated.confidenceThresholdPct());
            ps.setString(3, entityTypesJson);
            ps.setBoolean(4, updated.autoRasterize());
            ps.setString(5, updated.auditHmac());
            ps.setString(6, updated.status().name());
            ps.setString(7, updated.payloadSha256());
            ps.setInt(8, updated.version());
            ps.setTimestamp(9, Timestamp.from(updated.updatedAt()));
            ps.setString(10, updated.id());
            ps.setString(11, updated.tenantId());
            ps.setInt(12, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("updateBridgeWithOptimisticLock", ex);
        }
    }

    public boolean deleteByIdAndTenant(String id, String tenantId) {
        String sql = "DELETE FROM " + TABLE_BRIDGES + " WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("deleteByIdAndTenant", ex);
        }
    }

    public UsageLedgerEntry appendUsage(UsageLedgerEntry entry) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, bridge_id, operation, actor_id, idempotency_key,"
                        + " confidence_threshold_pct, http_status, event_type, correlation_id,"
                        + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.bridgeId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            if (entry.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, entry.idempotencyKey());
            }
            if (entry.confidenceThresholdPct() == null) {
                ps.setNull(7, Types.INTEGER);
            } else {
                ps.setInt(7, entry.confidenceThresholdPct());
            }
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
            return entry;
        } catch (SQLException ex) {
            throw translateSqlException("appendUsage", ex);
        }
    }

    public List<UsageLedgerEntry> listUsageByBridgeAndTenant(
            String bridgeId, String tenantId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        String sql =
                "SELECT id, tenant_id, bridge_id, operation, actor_id, idempotency_key,"
                        + " confidence_threshold_pct, http_status, event_type, correlation_id,"
                        + " created_at FROM "
                        + TABLE_USAGE
                        + " WHERE bridge_id = ? AND tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        List<UsageLedgerEntry> entries = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, bridgeId);
            ps.setString(2, tenantId);
            ps.setInt(3, safeLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer conf = rs.getObject("confidence_threshold_pct", Integer.class);
                    entries.add(
                            new UsageLedgerEntry(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("bridge_id"),
                                    rs.getString("operation"),
                                    rs.getString("actor_id"),
                                    rs.getString("idempotency_key"),
                                    conf,
                                    rs.getInt("http_status"),
                                    rs.getString("event_type"),
                                    rs.getString("correlation_id"),
                                    toInstant(rs.getTimestamp("created_at"))));
                }
            }
            return entries;
        } catch (SQLException ex) {
            throw translateSqlException("listUsageByBridgeAndTenant", ex);
        }
    }

    private BridgeRecord mapBridge(ResultSet rs) throws SQLException {
        return new BridgeRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("source_ocr_job_id"),
                DetectorProfile.valueOf(rs.getString("detector_profile")),
                rs.getInt("confidence_threshold_pct"),
                deserializeEntityTypes(rs.getString("entity_types_json")),
                rs.getBoolean("auto_rasterize"),
                rs.getString("audit_hmac"),
                BridgeStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private String serializeEntityTypes(List<String> entityTypes) {
        try {
            return objectMapper.writeValueAsString(entityTypes);
        } catch (RuntimeException ex) {
            throw new BridgeException(
                    500,
                    "SERIALIZATION_ERROR",
                    "Failed to serialize entityTypes payload: " + ex.getMessage(),
                    false);
        }
    }

    private List<String> deserializeEntityTypes(String json) {
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (RuntimeException ex) {
            throw new BridgeException(
                    500,
                    "DESERIALIZATION_ERROR",
                    "Failed to deserialize entityTypes payload: " + ex.getMessage(),
                    false);
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static BridgeException translateSqlException(String operation, SQLException ex) {
        String state = ex.getSQLState();
        if (state != null && state.startsWith("23")) {
            return new BridgeException(
                    409,
                    "DB_CONSTRAINT_VIOLATION",
                    operation + " violated database constraint: " + ex.getMessage(),
                    false);
        }
        return new BridgeException(
                500, "DATABASE_ERROR", operation + " failed: " + ex.getMessage(), true);
    }
}
