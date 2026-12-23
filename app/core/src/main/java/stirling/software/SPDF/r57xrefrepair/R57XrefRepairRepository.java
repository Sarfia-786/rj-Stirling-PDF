package stirling.software.SPDF.r57xrefrepair;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.R57XrefRepairException;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.RepairMode;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.RepairStatus;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UsageLedgerRecord;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.XrefRepairRecord;

/**
 * Pure JDBC repository backed strictly by an injected {@link DataSource}. Zero in-memory Map
 * fallbacks; all queries are tenant-scoped and use parameterized SQL.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R57XrefRepairRepository {

    private static final String TABLE_REPAIRS = "rj_stirling_pdf_xref_repairs_f57";
    private static final String TABLE_USAGE = "rj_stirling_pdf_xref_repair_usage_f57";

    private static final String SELECT_REPAIR_COLUMNS =
            "id, tenant_id, idempotency_key, source_doc_sha256, repair_mode, "
                    + "recovered_objects_count, linearize_output, repair_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private final DataSource dataSource;

    @Autowired
    public R57XrefRepairRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_57__create_rj_stirling_pdf_xref_repairs_f57.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public XrefRepairRecord insertRepair(XrefRepairRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_REPAIRS
                        + " (id, tenant_id, idempotency_key, source_doc_sha256, repair_mode, "
                        + "recovered_objects_count, linearize_output, repair_hmac, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.sourceDocSha256());
            ps.setString(5, record.repairMode().name());
            ps.setInt(6, record.recoveredObjectsCount());
            ps.setBoolean(7, record.linearizeOutput());
            ps.setString(8, record.repairHmac());
            ps.setString(9, record.status().name());
            ps.setString(10, record.payloadSha256());
            ps.setInt(11, record.version());
            ps.setString(12, record.createdBy());
            ps.setTimestamp(13, Timestamp.from(record.createdAt()));
            ps.setTimestamp(14, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            if (isUniqueConstraintViolation(ex)) {
                throw new R57XrefRepairException(
                        409,
                        "IDEMPOTENCY_KEY_CONFLICT",
                        "Repair job with the same tenant and idempotency key already exists",
                        false);
            }
            throw new R57XrefRepairException(
                    500, "DB_INSERT_FAILED", "Failed to persist xref repair record", true);
        }
    }

    public Optional<XrefRepairRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + SELECT_REPAIR_COLUMNS
                        + " FROM "
                        + TABLE_REPAIRS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRepairRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_QUERY_FAILED", "Failed to query xref repair by idempotency key", true);
        }
    }

    public Optional<XrefRepairRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + SELECT_REPAIR_COLUMNS
                        + " FROM "
                        + TABLE_REPAIRS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRepairRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_QUERY_FAILED", "Failed to load xref repair record", true);
        }
    }

    public List<XrefRepairRecord> listByTenant(String tenantId, int limit, int offset) {
        String sql =
                "SELECT "
                        + SELECT_REPAIR_COLUMNS
                        + " FROM "
                        + TABLE_REPAIRS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<XrefRepairRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, limit);
            ps.setInt(3, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapRepairRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_QUERY_FAILED", "Failed to list xref repair records", true);
        }
    }

    public boolean updateRepairWithOptimisticLock(XrefRepairRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_REPAIRS
                        + " SET repair_mode = ?, recovered_objects_count = ?, linearize_output = ?, "
                        + "repair_hmac = ?, status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.repairMode().name());
            ps.setInt(2, updated.recoveredObjectsCount());
            ps.setBoolean(3, updated.linearizeOutput());
            ps.setString(4, updated.repairHmac());
            ps.setString(5, updated.status().name());
            ps.setString(6, updated.payloadSha256());
            ps.setInt(7, updated.version());
            ps.setTimestamp(8, Timestamp.from(updated.updatedAt()));
            ps.setString(9, updated.tenantId());
            ps.setString(10, updated.id());
            ps.setInt(11, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_UPDATE_FAILED", "Failed to update xref repair record", true);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_REPAIRS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_DELETE_FAILED", "Failed to delete xref repair record", true);
        }
    }

    public void insertUsageLedger(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, repair_id, operation, actor_id, idempotency_key, "
                        + "recovered_objects_count, http_status, event_type, correlation_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.repairId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.recoveredObjectsCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_USAGE_INSERT_FAILED", "Failed to append usage ledger entry", true);
        }
    }

    public List<UsageLedgerRecord> listUsageByRepair(String tenantId, String repairId, int limit) {
        String sql =
                "SELECT id, tenant_id, repair_id, operation, actor_id, idempotency_key, "
                        + "recovered_objects_count, http_status, event_type, correlation_id, created_at "
                        + "FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? AND repair_id = ? "
                        + "ORDER BY created_at DESC, id ASC LIMIT ?";
        List<UsageLedgerRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, repairId);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsageRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new R57XrefRepairException(
                    500, "DB_USAGE_QUERY_FAILED", "Failed to query usage ledger", true);
        }
    }

    private static XrefRepairRecord mapRepairRow(ResultSet rs) throws SQLException {
        return new XrefRepairRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("source_doc_sha256"),
                RepairMode.valueOf(rs.getString("repair_mode")),
                rs.getInt("recovered_objects_count"),
                rs.getBoolean("linearize_output"),
                rs.getString("repair_hmac"),
                RepairStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static UsageLedgerRecord mapUsageRow(ResultSet rs) throws SQLException {
        return new UsageLedgerRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("repair_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("recovered_objects_count"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        if (state != null && (state.startsWith("23505") || state.startsWith("23"))) {
            return true;
        }
        String msg = ex.getMessage();
        return msg != null && msg.toLowerCase().contains("unique");
    }
}
