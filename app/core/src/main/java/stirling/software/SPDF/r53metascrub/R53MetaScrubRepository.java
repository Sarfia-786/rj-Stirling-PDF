package stirling.software.SPDF.r53metascrub;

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

import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.MetaScrubRecord;
import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.UsageEntry;
import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.UsageSummaryResponse;

/** JDBC DataSource repository for R43-F53 Metadata, XMP, JS & Embedded-File Scrub. */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R53MetaScrubRepository {

    private static final String TABLE = "rj_stirling_pdf_metadata_scrubs_f53";
    private static final String USAGE_TABLE = "rj_stirling_pdf_metadata_scrub_usage_f53";

    private final DataSource dataSource;

    @Autowired
    public R53MetaScrubRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_53__create_rj_stirling_pdf_metadata_scrubs_f53.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public MetaScrubRecord insert(MetaScrubRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE
                        + " (id, tenant_id, idempotency_key, profile_name, strip_xmp,"
                        + " strip_javascript, strip_embedded_files, strip_annotations, scrub_level,"
                        + " scrub_proof_hmac, status, payload_sha256, version, created_by,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.profileName());
            ps.setBoolean(5, record.stripXmp());
            ps.setBoolean(6, record.stripJavascript());
            ps.setBoolean(7, record.stripEmbeddedFiles());
            ps.setBoolean(8, record.stripAnnotations());
            ps.setString(9, record.scrubLevel());
            ps.setString(10, record.scrubProofHmac());
            ps.setString(11, record.status());
            ps.setString(12, record.payloadSha256());
            ps.setLong(13, record.version());
            ps.setString(14, record.createdBy());
            ps.setTimestamp(15, Timestamp.from(record.createdAt()));
            ps.setTimestamp(16, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert metadata scrub policy", ex);
        }
    }

    public Optional<MetaScrubRecord> findById(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, profile_name, strip_xmp,"
                        + " strip_javascript, strip_embedded_files, strip_annotations, scrub_level,"
                        + " scrub_proof_hmac, status, payload_sha256, version, created_by,"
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
            throw new IllegalStateException("Failed to find metadata scrub policy", ex);
        }
    }

    public Optional<MetaScrubRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, profile_name, strip_xmp,"
                        + " strip_javascript, strip_embedded_files, strip_annotations, scrub_level,"
                        + " scrub_proof_hmac, status, payload_sha256, version, created_by,"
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
                    "Failed to find metadata scrub policy by idempotency key", ex);
        }
    }

    public List<MetaScrubRecord> listByTenant(
            String tenantId, String statusFilter, int limit, int offset) {
        boolean hasStatus = statusFilter != null && !statusFilter.isBlank();
        String sql =
                "SELECT id, tenant_id, idempotency_key, profile_name, strip_xmp,"
                        + " strip_javascript, strip_embedded_files, strip_annotations, scrub_level,"
                        + " scrub_proof_hmac, status, payload_sha256, version, created_by,"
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
            List<MetaScrubRecord> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRecord(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list metadata scrub policies", ex);
        }
    }

    public Optional<MetaScrubRecord> updateWithOptimisticLock(
            MetaScrubRecord updated, long expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE
                        + " SET profile_name = ?, strip_xmp = ?, strip_javascript = ?,"
                        + " strip_embedded_files = ?, strip_annotations = ?, scrub_level = ?,"
                        + " scrub_proof_hmac = ?, status = ?, payload_sha256 = ?, version = ?,"
                        + " updated_at = ? WHERE tenant_id = ? AND id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.profileName());
            ps.setBoolean(2, updated.stripXmp());
            ps.setBoolean(3, updated.stripJavascript());
            ps.setBoolean(4, updated.stripEmbeddedFiles());
            ps.setBoolean(5, updated.stripAnnotations());
            ps.setString(6, updated.scrubLevel());
            ps.setString(7, updated.scrubProofHmac());
            ps.setString(8, updated.status());
            ps.setString(9, updated.payloadSha256());
            ps.setLong(10, updated.version());
            ps.setTimestamp(11, Timestamp.from(updated.updatedAt()));
            ps.setString(12, updated.tenantId());
            ps.setString(13, updated.id());
            ps.setLong(14, expectedVersion);
            return ps.executeUpdate() == 0 ? Optional.empty() : Optional.of(updated);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update metadata scrub policy", ex);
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
            throw new IllegalStateException("Failed to delete metadata scrub policy", ex);
        }
    }

    public void recordUsage(UsageEntry entry) {
        String sql =
                "INSERT INTO "
                        + USAGE_TABLE
                        + " (id, tenant_id, scrub_id, operation, actor_id, idempotency_key,"
                        + " flags_enabled_count, http_status, event_type, correlation_id,"
                        + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.scrubId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setString(6, entry.idempotencyKey());
            ps.setInt(7, entry.flagsEnabledCount());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.eventType());
            ps.setString(10, entry.correlationId());
            ps.setTimestamp(11, Timestamp.from(entry.createdAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record metadata scrub usage", ex);
        }
    }

    public UsageSummaryResponse summarizeUsage(String tenantId, int recentLimit) {
        String countSql =
                "SELECT operation, COUNT(*) AS cnt, SUM(flags_enabled_count) AS flags FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? GROUP BY operation";
        String recentSql =
                "SELECT id, tenant_id, scrub_id, operation, actor_id, idempotency_key,"
                        + " flags_enabled_count, http_status, event_type, correlation_id,"
                        + " created_at FROM "
                        + USAGE_TABLE
                        + " WHERE tenant_id = ? ORDER BY created_at DESC LIMIT ?";
        Map<String, Long> byOp = new LinkedHashMap<>();
        long total = 0L;
        long totalFlags = 0L;
        List<UsageEntry> recent = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long c = rs.getLong("cnt");
                        byOp.put(rs.getString("operation"), c);
                        total += c;
                        totalFlags += rs.getLong("flags");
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
                                        rs.getString("scrub_id"),
                                        rs.getString("operation"),
                                        rs.getString("actor_id"),
                                        rs.getString("idempotency_key"),
                                        rs.getInt("flags_enabled_count"),
                                        rs.getInt("http_status"),
                                        rs.getString("event_type"),
                                        rs.getString("correlation_id"),
                                        rs.getTimestamp("created_at").toInstant()));
                    }
                }
            }
            return new UsageSummaryResponse(tenantId, total, byOp, totalFlags, recent);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to summarize metadata scrub usage", ex);
        }
    }

    private static MetaScrubRecord mapRecord(ResultSet rs) throws SQLException {
        return new MetaScrubRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("profile_name"),
                rs.getBoolean("strip_xmp"),
                rs.getBoolean("strip_javascript"),
                rs.getBoolean("strip_embedded_files"),
                rs.getBoolean("strip_annotations"),
                rs.getString("scrub_level"),
                rs.getString("scrub_proof_hmac"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
