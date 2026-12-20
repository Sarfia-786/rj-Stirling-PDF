package stirling.software.SPDF.r79aiweights;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelResearchRecord;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelUsageEvent;

/**
 * JDBC repository for R43-F79 Open-Weight AI Model Research backed exclusively by a real {@link
 * DataSource}. All queries are strictly scoped by {@code tenant_id}.
 */
@Repository
public class R79AiWeightsRepository {

    private static final String TABLE_RESEARCH = "rj_stirling_pdf_ai_model_research_f79";
    private static final String TABLE_USAGE = "rj_stirling_pdf_ai_model_usage_f79";

    private static final String RESEARCH_COLUMNS =
            "id, tenant_id, idempotency_key, model_name, task_domain, license_tier, "
                    + "parameter_count_m, local_quantized, eval_hmac, status, payload_sha256, "
                    + "version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, model_id, operation, actor_id, idempotency_key, parameter_count_m, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R79AiWeightsRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public ModelResearchRecord insert(ModelResearchRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_RESEARCH
                        + " ("
                        + RESEARCH_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.modelName());
            ps.setString(5, record.taskDomain());
            ps.setString(6, record.licenseTier());
            ps.setInt(7, record.parameterCountM());
            ps.setBoolean(8, record.localQuantized());
            ps.setString(9, record.evalHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setInt(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert model research record", ex);
        }
    }

    public Optional<ModelResearchRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + RESEARCH_COLUMNS
                        + " FROM "
                        + TABLE_RESEARCH
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapResearchRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query model research record by id", ex);
        }
    }

    public Optional<ModelResearchRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + RESEARCH_COLUMNS
                        + " FROM "
                        + TABLE_RESEARCH
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapResearchRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to query model research record by idempotency key", ex);
        }
    }

    public List<ModelResearchRecord> listByTenant(
            String tenantId, String statusFilter, String taskDomainFilter, int limit, int offset) {
        StringBuilder sql =
                new StringBuilder(
                        "SELECT "
                                + RESEARCH_COLUMNS
                                + " FROM "
                                + TABLE_RESEARCH
                                + " WHERE tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);

        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND status = ?");
            params.add(statusFilter);
        }
        if (taskDomainFilter != null && !taskDomainFilter.isBlank()) {
            sql.append(" AND task_domain = ?");
            params.add(taskDomainFilter);
        }
        sql.append(" ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);

        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                Object param = params.get(i);
                if (param instanceof Integer intVal) {
                    ps.setInt(i + 1, intVal);
                } else {
                    ps.setString(i + 1, (String) param);
                }
            }
            List<ModelResearchRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapResearchRecord(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list model research records", ex);
        }
    }

    public boolean updateWithVersion(ModelResearchRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_RESEARCH
                        + " SET model_name = ?, task_domain = ?, license_tier = ?, "
                        + "parameter_count_m = ?, local_quantized = ?, eval_hmac = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.modelName());
            ps.setString(2, updated.taskDomain());
            ps.setString(3, updated.licenseTier());
            ps.setInt(4, updated.parameterCountM());
            ps.setBoolean(5, updated.localQuantized());
            ps.setString(6, updated.evalHmac());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setInt(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setInt(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update model research record", ex);
        }
    }

    public boolean delete(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_RESEARCH + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete model research record", ex);
        }
    }

    public ModelUsageEvent insertUsageEvent(ModelUsageEvent event) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.id());
            ps.setString(2, event.tenantId());
            ps.setString(3, event.modelId());
            ps.setString(4, event.operation());
            ps.setString(5, event.actorId());
            ps.setString(6, event.idempotencyKey());
            ps.setInt(7, event.parameterCountM());
            ps.setInt(8, event.httpStatus());
            ps.setString(9, event.eventType());
            ps.setString(10, event.correlationId());
            ps.setTimestamp(11, Timestamp.from(event.createdAt()));
            ps.executeUpdate();
            return event;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert model usage audit event", ex);
        }
    }

    public List<ModelUsageEvent> listUsageEvents(String tenantId, String modelId, int limit) {
        String sql =
                "SELECT "
                        + USAGE_COLUMNS
                        + " FROM "
                        + TABLE_USAGE
                        + " WHERE tenant_id = ? AND model_id = ? "
                        + "ORDER BY created_at DESC, id ASC LIMIT ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, modelId);
            ps.setInt(3, limit);
            List<ModelUsageEvent> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsageEvent(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list model usage events", ex);
        }
    }

    private static ModelResearchRecord mapResearchRecord(ResultSet rs) throws SQLException {
        return new ModelResearchRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("model_name"),
                rs.getString("task_domain"),
                rs.getString("license_tier"),
                rs.getInt("parameter_count_m"),
                rs.getBoolean("local_quantized"),
                rs.getString("eval_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static ModelUsageEvent mapUsageEvent(ResultSet rs) throws SQLException {
        return new ModelUsageEvent(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("model_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("parameter_count_m"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                rs.getTimestamp("created_at").toInstant());
    }
}
