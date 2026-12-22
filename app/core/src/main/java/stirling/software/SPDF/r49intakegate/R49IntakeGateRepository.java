package stirling.software.SPDF.r49intakegate;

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

import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.IntakeGateRecord;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.IntakeUsageRecord;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.R49GateException;

/**
 * Real JDBC repository backed directly by a Spring-managed {@link DataSource}. Zero in-memory
 * fallback maps are permitted in production storage.
 */
@Repository
public class R49IntakeGateRepository {

    private static final String TABLE_GATES = "rj_stirling_pdf_intake_gates_f49";
    private static final String TABLE_USAGE = "rj_stirling_pdf_intake_usage_f49";

    private static final String GATE_COLUMNS =
            "id, tenant_id, idempotency_key, gate_name, intake_channel, boundary_strategy, "
                    + "confidence_threshold_pct, max_split_documents, quarantine_on_low_confidence, "
                    + "gate_policy_hmac, status, payload_sha256, version, created_by, "
                    + "created_at, updated_at";

    private final DataSource dataSource;

    @Autowired
    public R49IntakeGateRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public Optional<IntakeGateRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + GATE_COLUMNS
                        + " FROM "
                        + TABLE_GATES
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapGate(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_READ_ERROR", "Failed to read intake gate record", true);
        }
    }

    public Optional<IntakeGateRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + GATE_COLUMNS
                        + " FROM "
                        + TABLE_GATES
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapGate(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_READ_ERROR", "Failed to query intake gate by idempotency key", true);
        }
    }

    public List<IntakeGateRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                hasStatus
                        ? "SELECT "
                                + GATE_COLUMNS
                                + " FROM "
                                + TABLE_GATES
                                + " WHERE tenant_id = ? AND status = ? "
                                + "ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?"
                        : "SELECT "
                                + GATE_COLUMNS
                                + " FROM "
                                + TABLE_GATES
                                + " WHERE tenant_id = ? "
                                + "ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?";
        List<IntakeGateRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (hasStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapGate(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_READ_ERROR", "Failed to list intake gate records", true);
        }
    }

    public IntakeGateRecord insert(IntakeGateRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_GATES
                        + " ("
                        + GATE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.gateName());
            ps.setString(5, record.intakeChannel());
            ps.setString(6, record.boundaryStrategy());
            ps.setInt(7, record.confidenceThresholdPct());
            ps.setInt(8, record.maxSplitDocuments());
            ps.setBoolean(9, record.quarantineOnLowConfidence());
            ps.setString(10, record.gatePolicyHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setInt(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            if (isUniqueViolation(ex)) {
                throw new R49GateException(
                        409,
                        "DUPLICATE_IDEMPOTENCY_KEY",
                        "An intake gate with this idempotency key already exists for the tenant");
            }
            throw new R49GateException(
                    500, "DB_WRITE_ERROR", "Failed to insert intake gate record", true);
        }
    }

    public boolean updateOptimistic(IntakeGateRecord record, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_GATES
                        + " SET gate_name = ?, intake_channel = ?, boundary_strategy = ?, "
                        + "confidence_threshold_pct = ?, max_split_documents = ?, "
                        + "quarantine_on_low_confidence = ?, gate_policy_hmac = ?, status = ?, "
                        + "payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.gateName());
            ps.setString(2, record.intakeChannel());
            ps.setString(3, record.boundaryStrategy());
            ps.setInt(4, record.confidenceThresholdPct());
            ps.setInt(5, record.maxSplitDocuments());
            ps.setBoolean(6, record.quarantineOnLowConfidence());
            ps.setString(7, record.gatePolicyHmac());
            ps.setString(8, record.status());
            ps.setString(9, record.payloadSha256());
            ps.setInt(10, record.version());
            ps.setTimestamp(11, Timestamp.from(record.updatedAt()));
            ps.setString(12, record.tenantId());
            ps.setString(13, record.id());
            ps.setInt(14, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_WRITE_ERROR", "Failed to update intake gate record", true);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_GATES + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_WRITE_ERROR", "Failed to delete intake gate record", true);
        }
    }

    public void appendUsage(IntakeUsageRecord usage) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " (id, tenant_id, gate_id, operation, actor_id, idempotency_key, "
                        + "max_split_documents, http_status, event_type, correlation_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.gateId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            ps.setString(6, usage.idempotencyKey());
            ps.setInt(7, usage.maxSplitDocuments());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_WRITE_ERROR", "Failed to append intake gate usage ledger entry", true);
        }
    }

    public List<IntakeUsageRecord> listUsage(String tenantId, String gateId, int limit) {
        String sql =
                "SELECT id, tenant_id, gate_id, operation, actor_id, idempotency_key, "
                        + "max_split_documents, http_status, event_type, correlation_id, created_at "
                        + "FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? AND gate_id = ? "
                        + "ORDER BY created_at DESC, id ASC LIMIT ?";
        List<IntakeUsageRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, gateId);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsage(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new R49GateException(
                    500, "DB_READ_ERROR", "Failed to read intake gate usage ledger", true);
        }
    }

    private static IntakeGateRecord mapGate(ResultSet rs) throws SQLException {
        return new IntakeGateRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("gate_name"),
                rs.getString("intake_channel"),
                rs.getString("boundary_strategy"),
                rs.getInt("confidence_threshold_pct"),
                rs.getInt("max_split_documents"),
                rs.getBoolean("quarantine_on_low_confidence"),
                rs.getString("gate_policy_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static IntakeUsageRecord mapUsage(ResultSet rs) throws SQLException {
        return new IntakeUsageRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("gate_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("max_split_documents"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static boolean isUniqueViolation(SQLException ex) {
        String state = ex.getSQLState();
        return state != null && state.startsWith("23");
    }
}
