package stirling.software.SPDF.r58tocbookmark;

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

import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.BookmarkStatus;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.R58TocBookmarkException;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.TocBookmarkRecord;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F58 Header/Footer, TOC & Auto-Bookmark templates and immutable
 * usage ledger. Uses a real injected DataSource with strict tenant scoping and no in-memory
 * fallback.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Repository
public class R58TocBookmarkRepository {

    private static final String TABLE_BOOKMARKS = "rj_stirling_pdf_toc_bookmarks_f58";
    private static final String TABLE_USAGE = "rj_stirling_pdf_toc_bookmark_usage_f58";

    private static final String BOOKMARK_COLUMNS =
            "id, tenant_id, idempotency_key, template_name, header_pattern, footer_pattern, "
                    + "toc_depth, auto_detect_headings, bookmark_hmac, status, "
                    + "payload_sha256, version, created_by, created_at, updated_at";

    private static final String USAGE_COLUMNS =
            "id, tenant_id, bookmark_id, operation, actor_id, idempotency_key, toc_depth, "
                    + "http_status, event_type, correlation_id, created_at";

    private final DataSource dataSource;

    @Autowired
    public R58TocBookmarkRepository(DataSource dataSource) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/migration/V43_58__create_rj_stirling_pdf_toc_bookmarks_f58.sql"))
                .execute(dataSource);
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public TocBookmarkRecord insertBookmark(TocBookmarkRecord record) {
        String sql =
                "INSERT INTO "
                        + TABLE_BOOKMARKS
                        + " ("
                        + BOOKMARK_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.idempotencyKey());
            ps.setString(4, record.templateName());
            ps.setString(5, record.headerPattern());
            ps.setString(6, record.footerPattern());
            ps.setInt(7, record.tocDepth());
            ps.setBoolean(8, record.autoDetectHeadings());
            ps.setString(9, record.bookmarkHmac());
            ps.setString(10, record.status().name());
            ps.setString(11, record.payloadSha256());
            ps.setInt(12, record.version());
            ps.setString(13, record.createdBy());
            ps.setTimestamp(14, Timestamp.from(record.createdAt()));
            ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to insert TOC bookmark template", ex);
        }
    }

    public Optional<TocBookmarkRecord> findBookmarkById(String tenantId, String id) {
        String sql =
                "SELECT "
                        + BOOKMARK_COLUMNS
                        + " FROM "
                        + TABLE_BOOKMARKS
                        + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapBookmark(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException("Failed to read TOC bookmark template", ex);
        }
    }

    public Optional<TocBookmarkRecord> findBookmarkByIdempotencyKey(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT "
                        + BOOKMARK_COLUMNS
                        + " FROM "
                        + TABLE_BOOKMARKS
                        + " WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapBookmark(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw translateSqlException(
                    "Failed to query TOC bookmark template by idempotency key", ex);
        }
    }

    public List<TocBookmarkRecord> listBookmarks(String tenantId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String sql =
                "SELECT "
                        + BOOKMARK_COLUMNS
                        + " FROM "
                        + TABLE_BOOKMARKS
                        + " WHERE tenant_id = ? ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ?";
        List<TocBookmarkRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, safeLimit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapBookmark(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list TOC bookmark templates", ex);
        }
    }

    public boolean updateBookmarkOptimistic(TocBookmarkRecord updated, int expectedVersion) {
        String sql =
                "UPDATE "
                        + TABLE_BOOKMARKS
                        + " SET template_name = ?, header_pattern = ?, footer_pattern = ?, "
                        + "toc_depth = ?, auto_detect_headings = ?, bookmark_hmac = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.templateName());
            ps.setString(2, updated.headerPattern());
            ps.setString(3, updated.footerPattern());
            ps.setInt(4, updated.tocDepth());
            ps.setBoolean(5, updated.autoDetectHeadings());
            ps.setString(6, updated.bookmarkHmac());
            ps.setString(7, updated.status().name());
            ps.setString(8, updated.payloadSha256());
            ps.setInt(9, updated.version());
            ps.setTimestamp(10, Timestamp.from(updated.updatedAt()));
            ps.setString(11, updated.id());
            ps.setString(12, updated.tenantId());
            ps.setInt(13, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to update TOC bookmark template", ex);
        }
    }

    public boolean deleteBookmark(String tenantId, String id) {
        String sql = "DELETE FROM " + TABLE_BOOKMARKS + " WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to delete TOC bookmark template", ex);
        }
    }

    public UsageLedgerRecord insertUsage(UsageLedgerRecord usage) {
        String sql =
                "INSERT INTO "
                        + TABLE_USAGE
                        + " ("
                        + USAGE_COLUMNS
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, usage.id());
            ps.setString(2, usage.tenantId());
            ps.setString(3, usage.bookmarkId());
            ps.setString(4, usage.operation());
            ps.setString(5, usage.actorId());
            if (usage.idempotencyKey() == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, usage.idempotencyKey());
            }
            ps.setInt(7, usage.tocDepth());
            ps.setInt(8, usage.httpStatus());
            ps.setString(9, usage.eventType());
            ps.setString(10, usage.correlationId());
            ps.setTimestamp(11, Timestamp.from(usage.createdAt()));
            ps.executeUpdate();
            return usage;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to append TOC bookmark usage record", ex);
        }
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String bookmarkIdFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        boolean filterByBookmark = bookmarkIdFilter != null && !bookmarkIdFilter.isBlank();
        String sql =
                filterByBookmark
                        ? "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? AND bookmark_id = ? "
                                + "ORDER BY created_at DESC, id ASC LIMIT ?"
                        : "SELECT "
                                + USAGE_COLUMNS
                                + " FROM "
                                + TABLE_USAGE
                                + " WHERE tenant_id = ? "
                                + "ORDER BY created_at DESC, id ASC LIMIT ?";
        List<UsageLedgerRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            if (filterByBookmark) {
                ps.setString(2, bookmarkIdFilter.trim());
                ps.setInt(3, safeLimit);
            } else {
                ps.setInt(2, safeLimit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapUsage(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw translateSqlException("Failed to list TOC bookmark usage records", ex);
        }
    }

    private static TocBookmarkRecord mapBookmark(ResultSet rs) throws SQLException {
        return new TocBookmarkRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("template_name"),
                rs.getString("header_pattern"),
                rs.getString("footer_pattern"),
                rs.getInt("toc_depth"),
                rs.getBoolean("auto_detect_headings"),
                rs.getString("bookmark_hmac"),
                BookmarkStatus.valueOf(rs.getString("status")),
                rs.getString("payload_sha256"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static UsageLedgerRecord mapUsage(ResultSet rs) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new UsageLedgerRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("bookmark_id"),
                rs.getString("operation"),
                rs.getString("actor_id"),
                rs.getString("idempotency_key"),
                rs.getInt("toc_depth"),
                rs.getInt("http_status"),
                rs.getString("event_type"),
                rs.getString("correlation_id"),
                createdAt == null ? Instant.EPOCH : createdAt.toInstant());
    }

    private static R58TocBookmarkException translateSqlException(String context, SQLException ex) {
        String state = ex.getSQLState();
        if ("23505".equals(state) || "23000".equals(state)) {
            return new R58TocBookmarkException(
                    409,
                    "UNIQUE_CONSTRAINT_VIOLATION",
                    context + ": duplicate key conflict",
                    false);
        }
        return new R58TocBookmarkException(
                503, "DATABASE_UNAVAILABLE", context + ": database operation failed", true);
    }
}
