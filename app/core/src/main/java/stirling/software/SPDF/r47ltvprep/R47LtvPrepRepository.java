package stirling.software.SPDF.r47ltvprep;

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

import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.LtvPrepJobRecord;
import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.UsageEntry;
import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.UsageSummaryResponse;

/** JDBC DataSource repository for R43-F47 R33 Pre-Sign AcroForm & LTV Prep. */
@Repository
public class R47LtvPrepRepository {

    private static final String TABLE = "rj_stirling_pdf_ltv_prep_jobs_f47";
    private static final String USAGE_TABLE = "rj_stirling_pdf_ltv_prep_usage_f47";

    private final DataSource dataSource;

    @Autowired
    public R47LtvPrepRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public LtvPrepJobRecord insert(LtvPrepJobRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, document_name, signature_field_count,"
                        + " pades_level, tsa_profile, embed_dss_revocation, prep_digest_hmac,"
                        + " status, payload_sha256, version, created_by, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.documentName());
            ps.setInt(5, record.signatureFieldCount());
            ps.setString(6, record.padesLevel());
            ps.setString(7, record.tsaProfile());
            ps.setBoolean(8, record.embedDssRevocation());
            ps.setString(9, record.prepDigestHmac());
            ps.setString(10, record.status());
            ps.setString(11, record.payloadSha256());
            ps.setLong(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert LTV prep job", ex);
        }
    }

    public Optional<LtvPrepJobRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_name, signature_field_count,"
                        + " pades_level, tsa_profile, embed_dss_revocation, prep_digest_hmac,"
                        + " status, payload_sha256, version, created_by, created_at, updated_at"
                        + " FROM "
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
            throw new IllegalStateException("Failed to find LTV prep job", ex);
        }
    }

    public Optional<LtvPrepJobRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_name, signature_field_count,"
                        + " pades_level, tsa_profile, embed_dss_revocation, prep_digest_hmac,"
                        + " status, payload_sha256, version, created_by, created_at, updated_at"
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
            throw new IllegalStateException("Failed to find LTV prep job by idempotency key", ex);
        }
    }

    public List<LtvPrepJobRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_name, signature_field_count,"
                        + " pades_level, tsa_profile, embed_dss_revocation, prep_digest_hmac,"
                        + " status, payload_sha256, version, created_by, created_at, updated_at"
                        + " FROM "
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
            List<LtvPrepJobRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list LTV prep jobs", ex);
        }
    }

    public Optional<LtvPrepJobRecord> updateWithOptimisticLock(
            LtvPrepJobRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET document_name = ?, signature_field_count = ?, pades_level = ?,"
                        + " tsa_profile = ?, embed_dss_revocation = ?, prep_digest_hmac = ?,"
                        + " status = ?, payload_sha256 = ?, version = ?, updated_at = ?"
                        + " WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.documentName());
            ps.setInt(2, updated.signatureFieldCount());
            ps.setString(3, updated.padesLevel());
            ps.setString(4, updated.tsaProfile());
            ps.setBoolean(5, updated.embedDssRevocation());
            ps.setString(6, updated.prepDigestHmac());
            ps.setString(7, updated.status());
            ps.setString(8, updated.payloadSha256());
            ps.setLong(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.tenantId());
            ps.setString(12, updated.id());
            ps.setLong(13, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update LTV prep job", ex);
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
            throw new IllegalStateException("Failed to delete LTV prep job", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, prep_job_id, operation, actor_id, idempotency_key,"
                        + " signature_field_count, http_status, event_type, correlation_id,"
                        + " created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.prepJobId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.signatureFieldCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record LTV prep usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String opSql =
                "SELECT operation, COUNT(*) AS cnt, COALESCE(SUM(signature_field_count), 0) AS"
                        + " sig_sum FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, prep_job_id, operation, actor_id, idempotency_key,"
                        + " signature_field_count, http_status, event_type, correlation_id,"
                        + " created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long totalSigFields = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(opSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
                        totalSigFields += rs.getLong("sig_sum");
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
                                        rs.getString("prep_job_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("signature_field_count"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            return new UsageSummaryResponse(tenantId, total, totalSigFields, byOp, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize LTV prep usage", ex);
        }
    }

    private static LtvPrepJobRecord mapRecord(ResultSet rs) throws SQLException {
        return new LtvPrepJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("document_name"),
                rs.getInt("signature_field_count"),
                rs.getString("pades_level"),
                rs.getString("tsa_profile"),
                rs.getBoolean("embed_dss_revocation"),
                rs.getString("prep_digest_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
