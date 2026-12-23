package stirling.software.SPDF.r42bates;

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

import stirling.software.SPDF.r42bates.R42BatesModels.BatesJobRecord;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesUsageEntry;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesUsageSummaryResponse;

/** JDBC DataSource repository for R43-F42 Legal Bates Stamping & Slip-Sheets. */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R42BatesRepository {

    private static final String TABLE = "rj_stirling_pdf_bates_jobs_f42";
    private static final String USAGE_TABLE = "rj_stirling_pdf_bates_usage_f42";

    private static final String SELECT_COLUMNS =
            "id, tenant_id, idempotency_key, matter_code, bates_prefix, start_number, page_count,"
                    + " zero_pad_width, end_bates_label, stamp_position, include_slip_sheets,"
                    + " custody_hmac, status, payload_sha256, version, created_by, created_at,"
                    + " updated_at";

    private final DataSource dataSource;

    @Autowired
    public R42BatesRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_42__create_rj_stirling_pdf_bates_jobs_f42.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public BatesJobRecord insert(BatesJobRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " ("
                        + SELECT_COLUMNS
                        + ")"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.matterCode());
            ps.setString(5, record.batesPrefix());
            ps.setLong(6, record.startNumber());
            ps.setInt(7, record.pageCount());
            ps.setInt(8, record.zeroPadWidth());
            ps.setString(9, record.endBatesLabel());
            ps.setString(10, record.stampPosition());
            ps.setBoolean(11, record.includeSlipSheets());
            ps.setString(12, record.custodyHmac());
            ps.setString(13, record.status());
            ps.setString(14, record.payloadSha256());
            ps.setLong(15, record.version());
            ps.setString(16, record.createdBy());
            ps.setTimestamp(17, Timestamp.from(record.createdAt()));
            ps.setTimestamp(18, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert Bates stamping job", ex);
        }
    }

    public Optional<BatesJobRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT " + SELECT_COLUMNS + " FROM " + TABLE + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRecord(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find Bates stamping job by id", ex);
        }
    }

    public Optional<BatesJobRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + SELECT_COLUMNS
                        + " FROM "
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
                    "Failed to find Bates stamping job by idempotency key", ex);
        }
    }

    public List<BatesJobRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean filterStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT "
                        + SELECT_COLUMNS
                        + " FROM "
                        + TABLE
                        + " WHERE tenant_id = ?"
                        + (filterStatus ? " AND status = ?" : "")
                        + " ORDER BY updated_at DESC, id ASC LIMIT ? OFFSET ?";
        List<BatesJobRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            ps.setString(idx++, tenantId);
            if (filterStatus) {
                ps.setString(idx++, statusFilter);
            }
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapRecord(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list Bates stamping jobs", ex);
        }
    }

    public boolean updateOptimistic(BatesJobRecord record, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET matter_code = ?, bates_prefix = ?, start_number = ?, page_count = ?,"
                        + " zero_pad_width = ?, end_bates_label = ?, stamp_position = ?,"
                        + " include_slip_sheets = ?, custody_hmac = ?, status = ?,"
                        + " payload_sha256 = ?, version = ?, updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.matterCode());
            ps.setString(2, record.batesPrefix());
            ps.setLong(3, record.startNumber());
            ps.setInt(4, record.pageCount());
            ps.setInt(5, record.zeroPadWidth());
            ps.setString(6, record.endBatesLabel());
            ps.setString(7, record.stampPosition());
            ps.setBoolean(8, record.includeSlipSheets());
            ps.setString(9, record.custodyHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setTimestamp(13, Timestamp.from(record.updatedAt()));
            ps.setString(14, record.tenantId());
            ps.setString(15, record.id());
            ps.setLong(16, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update Bates stamping job", ex);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete Bates stamping job", ex);
        }
    }

    public void appendUsage(BatesUsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, bates_job_id, operation, actor_id, idempotency_key,"
                        + " page_count, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.batesJobId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.pageCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append Bates usage ledger entry", ex);
        }
    }

    public BatesUsageSummaryResponse getUsageSummary(String tenantId, int limit) {
        String aggSql =
                "SELECT operation, COUNT(*) AS op_count, COALESCE(SUM(page_count), 0) AS total_pages"
                        + " FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation ORDER BY operation ASC";
        Map<String, Long> operationsByType = new LinkedHashMap<>();
        long totalOperations = 0L;
        long totalPages = 0L;
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(aggSql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String op = rs.getString("operation");
                    long count = rs.getLong("op_count");
                    long pages = rs.getLong("total_pages");
                    operationsByType.put(op, count);
                    totalOperations += count;
                    totalPages += pages;
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to aggregate Bates usage ledger", ex);
        }

        String listSql =
                "SELECT id, tenant_id, bates_job_id, operation, actor_id, idempotency_key,"
                        + " page_count, http_status, event_type, correlation_id, created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ?";
        List<BatesUsageEntry> recentEntries = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(listSql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    recentEntries.add(
                            new BatesUsageEntry(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("bates_job_id"),
                                    rs.getString("operation"),
                                    rs.getString("actor_id"),
                                    rs.getString("idempotency_key"),
                                    rs.getInt("page_count"),
                                    rs.getInt("http_status"),
                                    rs.getString("event_type"),
                                    rs.getString("correlation_id"),
                                    rs.getTimestamp("created_at").toInstant()));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list recent Bates usage entries", ex);
        }

        return new BatesUsageSummaryResponse(
                tenantId, totalOperations, operationsByType, totalPages, recentEntries);
    }

    private static BatesJobRecord mapRecord(ResultSet rs) throws SQLException {
        return new BatesJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("matter_code"),
                rs.getString("bates_prefix"),
                rs.getLong("start_number"),
                rs.getInt("page_count"),
                rs.getInt("zero_pad_width"),
                rs.getString("end_bates_label"),
                rs.getString("stamp_position"),
                rs.getBoolean("include_slip_sheets"),
                rs.getString("custody_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
