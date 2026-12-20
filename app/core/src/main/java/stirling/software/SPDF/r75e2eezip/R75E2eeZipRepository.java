package stirling.software.SPDF.r75e2eezip;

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

import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.E2eeArchiveRecord;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UsageEntry;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UsageSummaryResponse;

/** JDBC DataSource repository for R43-F75 R08 E2EE Encrypted Batch Archive. */
@Repository
public class R75E2eeZipRepository {

    private static final String TABLE = "rj_stirling_pdf_e2ee_archives_f75";
    private static final String USAGE_TABLE = "rj_stirling_pdf_e2ee_usage_f75";

    private final DataSource dataSource;

    @Autowired
    public R75E2eeZipRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public E2eeArchiveRecord insert(E2eeArchiveRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, archive_name, cipher_suite,"
                        + " kdf_algorithm, item_count, retention_days, archive_hmac, status,"
                        + " payload_sha256, version, created_by, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.archiveName());
            ps.setString(5, record.cipherSuite());
            ps.setString(6, record.kdfAlgorithm());
            ps.setInt(7, record.itemCount());
            ps.setInt(8, record.retentionDays());
            ps.setString(9, record.archiveHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert E2EE batch archive", ex);
        }
    }

    public Optional<E2eeArchiveRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, archive_name, cipher_suite, kdf_algorithm,"
                        + " item_count, retention_days, archive_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at FROM "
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
            throw new IllegalStateException("Failed to find E2EE batch archive", ex);
        }
    }

    public Optional<E2eeArchiveRecord> findByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, archive_name, cipher_suite, kdf_algorithm,"
                        + " item_count, retention_days, archive_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at FROM "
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
                    "Failed to find E2EE batch archive by idempotency key", ex);
        }
    }

    public List<E2eeArchiveRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, archive_name, cipher_suite, kdf_algorithm,"
                        + " item_count, retention_days, archive_hmac, status, payload_sha256,"
                        + " version, created_by, created_at, updated_at FROM "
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
            List<E2eeArchiveRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list E2EE batch archives", ex);
        }
    }

    public Optional<E2eeArchiveRecord> updateWithOptimisticLock(
            E2eeArchiveRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET archive_name = ?, item_count = ?, retention_days = ?,"
                        + " archive_hmac = ?, status = ?, payload_sha256 = ?, version = ?,"
                        + " updated_at = ? WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.archiveName());
            ps.setInt(2, updated.itemCount());
            ps.setInt(3, updated.retentionDays());
            ps.setString(4, updated.archiveHmac());
            ps.setString(5, updated.status());
            ps.setString(6, updated.payloadSha256());
            ps.setLong(7, updated.version());
            ps.setTimestamp(8, Timestamp.from(updated.updatedAt()));
            ps.setString(9, updated.tenantId());
            ps.setString(10, updated.id());
            ps.setLong(11, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update E2EE batch archive", ex);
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
            throw new IllegalStateException("Failed to delete E2EE batch archive", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, archive_id, operation, actor_id, idempotency_key,"
                        + " item_count, http_status, event_type, correlation_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.archiveId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.itemCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record E2EE archive usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, archive_id, operation, actor_id, idempotency_key,"
                        + " item_count, http_status, event_type, correlation_id, created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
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
                                        rs.getString("archive_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("item_count"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            return new UsageSummaryResponse(tenantId, total, byOp, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize E2EE archive usage", ex);
        }
    }

    private static E2eeArchiveRecord mapRecord(ResultSet rs) throws SQLException {
        return new E2eeArchiveRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("archive_name"),
                rs.getString("cipher_suite"),
                rs.getString("kdf_algorithm"),
                rs.getInt("item_count"),
                rs.getInt("retention_days"),
                rs.getString("archive_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
