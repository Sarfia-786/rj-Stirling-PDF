package stirling.software.SPDF.r26email;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r26email.R26EmailModels.EmailMessageRecord;
import stirling.software.SPDF.r26email.R26EmailModels.UsageLedgerRecord;

@Repository
public class R26EmailRepository {

    public static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String VERSION_CONFLICT = "VERSION_CONFLICT";

    private final DataSource dataSource;
    private final Map<String, EmailMessageRecord> messages = new ConcurrentHashMap<>();
    private final Map<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final Map<String, List<String>> eventsByMessage = new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    public R26EmailRepository() {
        this.dataSource = null;
    }

    @Autowired
    public R26EmailRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public EmailMessageRecord save(EmailMessageRecord record) {
        if (dataSource != null) {
            return saveJdbc(record);
        }
        String key = record.tenantId() + "|" + record.idempotencyKey();
        String existingId = idempotencyIndex.putIfAbsent(key, record.id());
        if (existingId != null) {
            EmailMessageRecord existing = messages.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(record.payloadSha256())) {
                    throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
                }
                return existing;
            }
        }
        messages.put(record.id(), record);
        return record;
    }

    public Optional<EmailMessageRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            return findByIdempotencyKeyJdbc(tenantId, idempotencyKey);
        }
        String id = idempotencyIndex.get(tenantId + "|" + idempotencyKey);
        return id == null ? Optional.empty() : Optional.ofNullable(messages.get(id));
    }

    public Optional<EmailMessageRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        EmailMessageRecord r = messages.get(id);
        if (r == null || !r.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(r);
    }

    public List<EmailMessageRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        List<EmailMessageRecord> out = new ArrayList<>();
        for (EmailMessageRecord r : messages.values()) {
            if (r.tenantId().equals(tenantId)) {
                out.add(r);
            }
        }
        out.sort(Comparator.comparing(EmailMessageRecord::createdAt).reversed());
        return out;
    }

    public EmailMessageRecord updateStatusOptimistic(
            String tenantId, String id, long expectedVersion, String status, Instant updatedAt) {
        if (dataSource != null) {
            return updateStatusJdbc(tenantId, id, expectedVersion, status, updatedAt);
        }
        EmailMessageRecord updated =
                messages.computeIfPresent(
                        id,
                        (k, existing) -> {
                            if (!existing.tenantId().equals(tenantId)) {
                                return existing;
                            }
                            if (existing.version() != expectedVersion) {
                                throw new IllegalStateException(VERSION_CONFLICT);
                            }
                            return new EmailMessageRecord(
                                    existing.id(),
                                    existing.tenantId(),
                                    existing.idempotencyKey(),
                                    existing.fromAddress(),
                                    existing.toAddress(),
                                    existing.subject(),
                                    existing.templateKey(),
                                    existing.bodyText(),
                                    existing.messageSha256(),
                                    existing.replySignatureHmac(),
                                    existing.direction(),
                                    status,
                                    existing.degradedMode(),
                                    existing.payloadSha256(),
                                    existing.version() + 1,
                                    existing.createdBy(),
                                    existing.createdAt(),
                                    updatedAt);
                        });
        if (updated == null || !updated.tenantId().equals(tenantId)) {
            throw new IllegalArgumentException("NOT_FOUND");
        }
        return updated;
    }

    public boolean delete(String tenantId, String id) {
        if (dataSource != null) {
            return deleteJdbc(tenantId, id);
        }
        EmailMessageRecord existing = messages.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        messages.remove(id);
        idempotencyIndex.remove(tenantId + "|" + existing.idempotencyKey());
        eventsByMessage.remove(id);
        return true;
    }

    public void appendEvent(
            String eventId,
            String messageId,
            String tenantId,
            String eventType,
            String payloadJson,
            Instant createdAt) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO rj_stirling_pdf_email_edge_events_f26 (event_id, message_id, tenant_id, event_type, payload_json, created_at) VALUES (?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, eventId);
                ps.setString(2, messageId);
                ps.setString(3, tenantId);
                ps.setString(4, eventType);
                ps.setString(5, payloadJson);
                ps.setTimestamp(6, Timestamp.from(createdAt));
                ps.executeUpdate();
                return;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_EVENT_INSERT_FAILED", e);
            }
        }
        eventsByMessage.computeIfAbsent(messageId, k -> new CopyOnWriteArrayList<>()).add(eventId);
    }

    public void appendUsage(UsageLedgerRecord entry) {
        if (dataSource != null) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO rj_stirling_pdf_email_edge_usage_f26 (ledger_id, tenant_id, message_id, action, units, actor, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, entry.ledgerId());
                ps.setString(2, entry.tenantId());
                ps.setString(3, entry.messageId());
                ps.setString(4, entry.action());
                ps.setInt(5, entry.units());
                ps.setString(6, entry.actor());
                ps.setTimestamp(7, Timestamp.from(entry.recordedAt()));
                ps.executeUpdate();
                return;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_INSERT_FAILED", e);
            }
        }
        usageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        if (dataSource != null) {
            List<UsageLedgerRecord> out = new ArrayList<>();
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "SELECT ledger_id, tenant_id, message_id, action, units, actor, recorded_at FROM rj_stirling_pdf_email_edge_usage_f26 WHERE tenant_id = ? ORDER BY recorded_at DESC")) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(
                                new UsageLedgerRecord(
                                        rs.getString("ledger_id"),
                                        rs.getString("tenant_id"),
                                        rs.getString("message_id"),
                                        rs.getString("action"),
                                        rs.getInt("units"),
                                        rs.getString("actor"),
                                        rs.getTimestamp("recorded_at").toInstant()));
                    }
                }
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("DB_USAGE_QUERY_FAILED", e);
            }
        }
        return usageLedger.stream()
                .filter(u -> u.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    public int countEventsForMessage(String messageId) {
        List<String> list = eventsByMessage.get(messageId);
        return list == null ? 0 : list.size();
    }

    private EmailMessageRecord saveJdbc(EmailMessageRecord r) {
        Optional<EmailMessageRecord> existing =
                findByIdempotencyKeyJdbc(r.tenantId(), r.idempotencyKey());
        if (existing.isPresent()) {
            if (!existing.get().payloadSha256().equals(r.payloadSha256())) {
                throw new IllegalStateException(IDEMPOTENCY_CONFLICT);
            }
            return existing.get();
        }
        String sql =
                "INSERT INTO rj_stirling_pdf_email_edge_messages_f26 "
                        + "(id, tenant_id, idempotency_key, from_address, to_address, subject, template_key, body_text, "
                        + "message_sha256, reply_signature_hmac, direction, status, degraded_mode, payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, r.id());
            ps.setString(2, r.tenantId());
            ps.setString(3, r.idempotencyKey());
            ps.setString(4, r.fromAddress());
            ps.setString(5, r.toAddress());
            ps.setString(6, r.subject());
            ps.setString(7, r.templateKey());
            ps.setString(8, r.bodyText());
            ps.setString(9, r.messageSha256());
            ps.setString(10, r.replySignatureHmac());
            ps.setString(11, r.direction());
            ps.setString(12, r.status());
            ps.setBoolean(13, r.degradedMode());
            ps.setString(14, r.payloadSha256());
            ps.setLong(15, r.version());
            ps.setString(16, r.createdBy());
            ps.setTimestamp(17, Timestamp.from(r.createdAt()));
            ps.setTimestamp(18, Timestamp.from(r.updatedAt()));
            ps.executeUpdate();
            return r;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_INSERT_FAILED", e);
        }
    }

    private Optional<EmailMessageRecord> findByIdempotencyKeyJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_email_edge_messages_f26 WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private Optional<EmailMessageRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_email_edge_messages_f26 WHERE tenant_id = ? AND id = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB_QUERY_FAILED", e);
        }
    }

    private List<EmailMessageRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_email_edge_messages_f26 WHERE tenant_id = ? ORDER BY created_at DESC";
        List<EmailMessageRecord> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRow(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_LIST_FAILED", e);
        }
    }

    private EmailMessageRecord updateStatusJdbc(
            String tenantId, String id, long expectedVersion, String status, Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_email_edge_messages_f26 SET status = ?, version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, status);
            ps.setTimestamp(2, Timestamp.from(updatedAt));
            ps.setString(3, id);
            ps.setString(4, tenantId);
            ps.setLong(5, expectedVersion);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                Optional<EmailMessageRecord> current = findByIdJdbc(tenantId, id);
                if (current.isEmpty()) {
                    throw new IllegalArgumentException("NOT_FOUND");
                }
                throw new IllegalStateException(VERSION_CONFLICT);
            }
            return findByIdJdbc(tenantId, id).orElseThrow();
        } catch (SQLException e) {
            throw new IllegalStateException("DB_UPDATE_FAILED", e);
        }
    }

    private boolean deleteJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_email_edge_messages_f26 WHERE id = ? AND tenant_id = ?";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("DB_DELETE_FAILED", e);
        }
    }

    private EmailMessageRecord mapRow(ResultSet rs) throws SQLException {
        return new EmailMessageRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("from_address"),
                rs.getString("to_address"),
                rs.getString("subject"),
                rs.getString("template_key"),
                rs.getString("body_text"),
                rs.getString("message_sha256"),
                rs.getString("reply_signature_hmac"),
                rs.getString("direction"),
                rs.getString("status"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
