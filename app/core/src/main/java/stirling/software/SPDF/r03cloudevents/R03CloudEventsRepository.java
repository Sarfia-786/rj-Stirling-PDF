package stirling.software.SPDF.r03cloudevents;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DeliveryAttemptRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.EnqueueOutcome;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.OutboxEventRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.UsageLedgerRecord;

/**
 * Dual-mode repository for R43-F13 CloudEvents outbox, cascading delivery attempts, and immutable
 * usage ledger.
 *
 * <p>Uses standard JDBC prepared statements when a {@link DataSource} is configured and a
 * thread-safe {@link ConcurrentHashMap} store when running in unit-test / no-DataSource mode.
 */
@Repository
public class R03CloudEventsRepository {

    public static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String CODE_VERSION_CONFLICT = "VERSION_CONFLICT";

    private static final String SQL_FIND_BY_IDEM =
            """
            SELECT id, tenant_id, idempotency_key, event_type, source, subject, target_url,
                   payload_json, payload_sha256, hmac_signature, status, attempt_count,
                   next_retry_at, version, degraded_mode, created_by, created_at, updated_at
            FROM rj_stirling_pdf_cloudevents_outbox_f13
            WHERE tenant_id = ? AND idempotency_key = ?
            """;

    private static final String SQL_INSERT_OUTBOX =
            """
            INSERT INTO rj_stirling_pdf_cloudevents_outbox_f13 (
                id, tenant_id, idempotency_key, event_type, source, subject, target_url,
                payload_json, payload_sha256, hmac_signature, status, attempt_count,
                next_retry_at, version, degraded_mode, created_by, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_FIND_BY_ID =
            """
            SELECT id, tenant_id, idempotency_key, event_type, source, subject, target_url,
                   payload_json, payload_sha256, hmac_signature, status, attempt_count,
                   next_retry_at, version, degraded_mode, created_by, created_at, updated_at
            FROM rj_stirling_pdf_cloudevents_outbox_f13
            WHERE id = ? AND tenant_id = ?
            """;

    private static final String SQL_LIST_BY_TENANT =
            """
            SELECT id, tenant_id, idempotency_key, event_type, source, subject, target_url,
                   payload_json, payload_sha256, hmac_signature, status, attempt_count,
                   next_retry_at, version, degraded_mode, created_by, created_at, updated_at
            FROM rj_stirling_pdf_cloudevents_outbox_f13
            WHERE tenant_id = ?
            ORDER BY created_at DESC
            """;

    private static final String SQL_UPDATE_OUTBOX_OCC =
            """
            UPDATE rj_stirling_pdf_cloudevents_outbox_f13
            SET status = ?, attempt_count = ?, next_retry_at = ?, version = version + 1,
                degraded_mode = ?, updated_at = ?
            WHERE id = ? AND tenant_id = ? AND version = ?
            """;

    private static final String SQL_DELETE_DELIVERIES_BY_OUTBOX =
            """
            DELETE FROM rj_stirling_pdf_cloudevents_deliveries_f13
            WHERE outbox_id = ? AND tenant_id = ?
            """;

    private static final String SQL_DELETE_OUTBOX =
            """
            DELETE FROM rj_stirling_pdf_cloudevents_outbox_f13
            WHERE id = ? AND tenant_id = ?
            """;

    private static final String SQL_INSERT_DELIVERY =
            """
            INSERT INTO rj_stirling_pdf_cloudevents_deliveries_f13 (
                id, outbox_id, tenant_id, attempt_number, http_status, outcome,
                latency_ms, error_message, attempted_by, attempted_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_LIST_DELIVERIES =
            """
            SELECT id, outbox_id, tenant_id, attempt_number, http_status, outcome,
                   latency_ms, error_message, attempted_by, attempted_at
            FROM rj_stirling_pdf_cloudevents_deliveries_f13
            WHERE outbox_id = ? AND tenant_id = ?
            ORDER BY attempt_number ASC
            """;

    private static final String SQL_INSERT_USAGE =
            """
            INSERT INTO rj_stirling_pdf_cloudevents_usage_f13 (
                id, tenant_id, principal_id, operation, outbox_id, status_code,
                latency_ms, payload_bytes, degraded_mode, correlation_id, recorded_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_LIST_USAGE =
            """
            SELECT id, tenant_id, principal_id, operation, outbox_id, status_code,
                   latency_ms, payload_bytes, degraded_mode, correlation_id, recorded_at
            FROM rj_stirling_pdf_cloudevents_usage_f13
            WHERE tenant_id = ?
            ORDER BY recorded_at DESC
            """;

    private final DataSource dataSource;

    private final Object memLock = new Object();
    private final ConcurrentHashMap<String, OutboxEventRecord> outboxById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<DeliveryAttemptRecord>>
            deliveriesByOutboxId = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> usageLedger =
            new CopyOnWriteArrayList<>();

    public R03CloudEventsRepository() {
        this(null);
    }

    @Autowired
    public R03CloudEventsRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Inserts a new outbox event or returns an existing record for identical tenant + idempotency
     * key + payload hash. Throws {@link IllegalStateException} with {@code IDEMPOTENCY_CONFLICT} if
     * the same tenant and idempotency key already exist with a different payload hash.
     */
    public EnqueueOutcome saveIdempotent(OutboxEventRecord candidate) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        if (dataSource == null) {
            return saveIdempotentInMemory(candidate);
        }
        return saveIdempotentJdbc(candidate);
    }

    public Optional<OutboxEventRecord> findById(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return Optional.empty();
        }
        if (dataSource == null) {
            OutboxEventRecord rec = outboxById.get(id);
            if (rec == null || !tenantId.equals(rec.tenantId())) {
                return Optional.empty();
            }
            return Optional.of(rec);
        }
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_FIND_BY_ID)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapOutboxRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to fetch CloudEvents outbox record", ex);
        }
    }

    public List<OutboxEventRecord> listByTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        if (dataSource == null) {
            List<OutboxEventRecord> result = new ArrayList<>();
            for (OutboxEventRecord rec : outboxById.values()) {
                if (tenantId.equals(rec.tenantId())) {
                    result.add(rec);
                }
            }
            result.sort(Comparator.comparing(OutboxEventRecord::createdAt).reversed());
            return List.copyOf(result);
        }
        List<OutboxEventRecord> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_LIST_BY_TENANT)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapOutboxRow(rs));
                }
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list CloudEvents outbox records", ex);
        }
    }

    /**
     * Updates an outbox record using optimistic concurrency control on {@code expectedVersion} and
     * appends the corresponding delivery attempt atomically.
     */
    public OutboxEventRecord updateWithOptimisticLock(
            String tenantId,
            String id,
            long expectedVersion,
            String newStatus,
            int newAttemptCount,
            Instant nextRetryAt,
            boolean degradedMode,
            Instant updatedAt,
            DeliveryAttemptRecord deliveryAttempt) {
        if (dataSource == null) {
            return updateWithOptimisticLockInMemory(
                    tenantId,
                    id,
                    expectedVersion,
                    newStatus,
                    newAttemptCount,
                    nextRetryAt,
                    degradedMode,
                    updatedAt,
                    deliveryAttempt);
        }
        return updateWithOptimisticLockJdbc(
                tenantId,
                id,
                expectedVersion,
                newStatus,
                newAttemptCount,
                nextRetryAt,
                degradedMode,
                updatedAt,
                deliveryAttempt);
    }

    /**
     * Deletes an outbox record and cascades removal of its delivery attempts without resurrecting
     * deleted state or touching the immutable usage ledger.
     */
    public boolean deleteCascading(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return false;
        }
        if (dataSource == null) {
            synchronized (memLock) {
                OutboxEventRecord existing = outboxById.get(id);
                if (existing == null || !tenantId.equals(existing.tenantId())) {
                    return false;
                }
                outboxById.remove(id);
                idempotencyIndex.remove(idemKey(tenantId, existing.idempotencyKey()));
                deliveriesByOutboxId.remove(id);
                return true;
            }
        }
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement delDeliv =
                        conn.prepareStatement(SQL_DELETE_DELIVERIES_BY_OUTBOX)) {
                    delDeliv.setString(1, id);
                    delDeliv.setString(2, tenantId);
                    delDeliv.executeUpdate();
                }
                int deleted;
                try (PreparedStatement delOutbox = conn.prepareStatement(SQL_DELETE_OUTBOX)) {
                    delOutbox.setString(1, id);
                    delOutbox.setString(2, tenantId);
                    deleted = delOutbox.executeUpdate();
                }
                conn.commit();
                return deleted > 0;
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete CloudEvents outbox record", ex);
        }
    }

    public List<DeliveryAttemptRecord> listDeliveries(String tenantId, String outboxId) {
        if (tenantId == null || outboxId == null) {
            return List.of();
        }
        if (dataSource == null) {
            CopyOnWriteArrayList<DeliveryAttemptRecord> list = deliveriesByOutboxId.get(outboxId);
            if (list == null) {
                return List.of();
            }
            List<DeliveryAttemptRecord> filtered = new ArrayList<>();
            for (DeliveryAttemptRecord d : list) {
                if (tenantId.equals(d.tenantId())) {
                    filtered.add(d);
                }
            }
            filtered.sort(Comparator.comparingInt(DeliveryAttemptRecord::attemptNumber));
            return List.copyOf(filtered);
        }
        List<DeliveryAttemptRecord> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_LIST_DELIVERIES)) {
            ps.setString(1, outboxId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapDeliveryRow(rs));
                }
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list delivery attempts", ex);
        }
    }

    /** Appends an immutable usage record; usage entries are never updated or deleted. */
    public UsageLedgerRecord appendUsage(UsageLedgerRecord record) {
        Objects.requireNonNull(record, "usage record must not be null");
        if (dataSource == null) {
            usageLedger.add(record);
            return record;
        }
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_INSERT_USAGE)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.principalId());
            ps.setString(4, record.operation());
            if (record.outboxId() == null) {
                ps.setNull(5, Types.VARCHAR);
            } else {
                ps.setString(5, record.outboxId());
            }
            ps.setInt(6, record.statusCode());
            ps.setLong(7, record.latencyMs());
            ps.setInt(8, record.payloadBytes());
            ps.setBoolean(9, record.degradedMode());
            if (record.correlationId() == null) {
                ps.setNull(10, Types.VARCHAR);
            } else {
                ps.setString(10, record.correlationId());
            }
            ps.setTimestamp(11, Timestamp.from(record.recordedAt()));
            ps.executeUpdate();
            return record;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append usage ledger record", ex);
        }
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        if (dataSource == null) {
            List<UsageLedgerRecord> result = new ArrayList<>();
            for (UsageLedgerRecord rec : usageLedger) {
                if (tenantId.equals(rec.tenantId())) {
                    result.add(rec);
                }
            }
            result.sort(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed());
            return List.copyOf(result);
        }
        List<UsageLedgerRecord> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SQL_LIST_USAGE)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapUsageRow(rs));
                }
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list usage ledger records", ex);
        }
    }

    private EnqueueOutcome saveIdempotentInMemory(OutboxEventRecord candidate) {
        synchronized (memLock) {
            String key = idemKey(candidate.tenantId(), candidate.idempotencyKey());
            String existingId = idempotencyIndex.get(key);
            if (existingId != null) {
                OutboxEventRecord existing = outboxById.get(existingId);
                if (existing != null) {
                    if (existing.payloadSha256().equals(candidate.payloadSha256())
                            && existing.targetUrl().equals(candidate.targetUrl())
                            && existing.eventType().equals(candidate.eventType())) {
                        return new EnqueueOutcome(existing, true);
                    }
                    throw new IllegalStateException(CODE_IDEMPOTENCY_CONFLICT);
                }
            }
            outboxById.put(candidate.id(), candidate);
            idempotencyIndex.put(key, candidate.id());
            return new EnqueueOutcome(candidate, false);
        }
    }

    private EnqueueOutcome saveIdempotentJdbc(OutboxEventRecord candidate) {
        try (Connection conn = dataSource.getConnection()) {
            Optional<OutboxEventRecord> existing =
                    findByIdempotencyKeyJdbc(
                            conn, candidate.tenantId(), candidate.idempotencyKey());
            if (existing.isPresent()) {
                OutboxEventRecord rec = existing.get();
                if (rec.payloadSha256().equals(candidate.payloadSha256())
                        && rec.targetUrl().equals(candidate.targetUrl())
                        && rec.eventType().equals(candidate.eventType())) {
                    return new EnqueueOutcome(rec, true);
                }
                throw new IllegalStateException(CODE_IDEMPOTENCY_CONFLICT);
            }
            try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_OUTBOX)) {
                ps.setString(1, candidate.id());
                ps.setString(2, candidate.tenantId());
                ps.setString(3, candidate.idempotencyKey());
                ps.setString(4, candidate.eventType());
                ps.setString(5, candidate.source());
                if (candidate.subject() == null) {
                    ps.setNull(6, Types.VARCHAR);
                } else {
                    ps.setString(6, candidate.subject());
                }
                ps.setString(7, candidate.targetUrl());
                ps.setString(8, candidate.payloadJson());
                ps.setString(9, candidate.payloadSha256());
                ps.setString(10, candidate.hmacSignature());
                ps.setString(11, candidate.status());
                ps.setInt(12, candidate.attemptCount());
                if (candidate.nextRetryAt() == null) {
                    ps.setNull(13, Types.TIMESTAMP_WITH_TIMEZONE);
                } else {
                    ps.setTimestamp(13, Timestamp.from(candidate.nextRetryAt()));
                }
                ps.setLong(14, candidate.version());
                ps.setBoolean(15, candidate.degradedMode());
                ps.setString(16, candidate.createdBy());
                ps.setTimestamp(17, Timestamp.from(candidate.createdAt()));
                ps.setTimestamp(18, Timestamp.from(candidate.updatedAt()));
                ps.executeUpdate();
                return new EnqueueOutcome(candidate, false);
            } catch (SQLException insertEx) {
                Optional<OutboxEventRecord> raced =
                        findByIdempotencyKeyJdbc(
                                conn, candidate.tenantId(), candidate.idempotencyKey());
                if (raced.isPresent()) {
                    OutboxEventRecord rec = raced.get();
                    if (rec.payloadSha256().equals(candidate.payloadSha256())
                            && rec.targetUrl().equals(candidate.targetUrl())
                            && rec.eventType().equals(candidate.eventType())) {
                        return new EnqueueOutcome(rec, true);
                    }
                    throw new IllegalStateException(CODE_IDEMPOTENCY_CONFLICT);
                }
                throw insertEx;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save CloudEvents outbox record", ex);
        }
    }

    private Optional<OutboxEventRecord> findByIdempotencyKeyJdbc(
            Connection conn, String tenantId, String idempotencyKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_FIND_BY_IDEM)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapOutboxRow(rs)) : Optional.empty();
            }
        }
    }

    private OutboxEventRecord updateWithOptimisticLockInMemory(
            String tenantId,
            String id,
            long expectedVersion,
            String newStatus,
            int newAttemptCount,
            Instant nextRetryAt,
            boolean degradedMode,
            Instant updatedAt,
            DeliveryAttemptRecord deliveryAttempt) {
        synchronized (memLock) {
            OutboxEventRecord current = outboxById.get(id);
            if (current == null || !tenantId.equals(current.tenantId())) {
                throw new NoSuchElementException("Outbox event not found");
            }
            if (current.version() != expectedVersion) {
                throw new IllegalStateException(CODE_VERSION_CONFLICT);
            }
            OutboxEventRecord updated =
                    new OutboxEventRecord(
                            current.id(),
                            current.tenantId(),
                            current.idempotencyKey(),
                            current.specVersion(),
                            current.eventType(),
                            current.source(),
                            current.subject(),
                            current.targetUrl(),
                            current.dataContentType(),
                            current.payloadJson(),
                            current.payloadSha256(),
                            current.hmacSignature(),
                            newStatus,
                            newAttemptCount,
                            nextRetryAt,
                            current.version() + 1L,
                            degradedMode,
                            current.createdBy(),
                            current.createdAt(),
                            updatedAt);
            outboxById.put(id, updated);
            if (deliveryAttempt != null) {
                deliveriesByOutboxId
                        .computeIfAbsent(id, k -> new CopyOnWriteArrayList<>())
                        .add(deliveryAttempt);
            }
            return updated;
        }
    }

    private OutboxEventRecord updateWithOptimisticLockJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            String newStatus,
            int newAttemptCount,
            Instant nextRetryAt,
            boolean degradedMode,
            Instant updatedAt,
            DeliveryAttemptRecord deliveryAttempt) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(SQL_UPDATE_OUTBOX_OCC)) {
                    ps.setString(1, newStatus);
                    ps.setInt(2, newAttemptCount);
                    if (nextRetryAt == null) {
                        ps.setNull(3, Types.TIMESTAMP_WITH_TIMEZONE);
                    } else {
                        ps.setTimestamp(3, Timestamp.from(nextRetryAt));
                    }
                    ps.setBoolean(4, degradedMode);
                    ps.setTimestamp(5, Timestamp.from(updatedAt));
                    ps.setString(6, id);
                    ps.setString(7, tenantId);
                    ps.setLong(8, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }
                if (updatedRows == 0) {
                    conn.rollback();
                    Optional<OutboxEventRecord> existing = findById(tenantId, id);
                    if (existing.isEmpty()) {
                        throw new NoSuchElementException("Outbox event not found");
                    }
                    throw new IllegalStateException(CODE_VERSION_CONFLICT);
                }
                if (deliveryAttempt != null) {
                    try (PreparedStatement dps = conn.prepareStatement(SQL_INSERT_DELIVERY)) {
                        dps.setString(1, deliveryAttempt.id());
                        dps.setString(2, deliveryAttempt.outboxId());
                        dps.setString(3, deliveryAttempt.tenantId());
                        dps.setInt(4, deliveryAttempt.attemptNumber());
                        if (deliveryAttempt.httpStatus() == null) {
                            dps.setNull(5, Types.INTEGER);
                        } else {
                            dps.setInt(5, deliveryAttempt.httpStatus());
                        }
                        dps.setString(6, deliveryAttempt.outcome());
                        dps.setLong(7, deliveryAttempt.latencyMs());
                        if (deliveryAttempt.errorMessage() == null) {
                            dps.setNull(8, Types.VARCHAR);
                        } else {
                            dps.setString(8, deliveryAttempt.errorMessage());
                        }
                        dps.setString(9, deliveryAttempt.attemptedBy());
                        dps.setTimestamp(10, Timestamp.from(deliveryAttempt.attemptedAt()));
                        dps.executeUpdate();
                    }
                }
                conn.commit();
                return findById(tenantId, id)
                        .orElseThrow(() -> new NoSuchElementException("Outbox event not found"));
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update CloudEvents outbox record", ex);
        }
    }

    private static String idemKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    private static OutboxEventRecord mapOutboxRow(ResultSet rs) throws SQLException {
        Timestamp nextRetryTs = rs.getTimestamp("next_retry_at");
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        return new OutboxEventRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                R03CloudEventsModels.CLOUDEVENTS_SPEC_VERSION,
                rs.getString("event_type"),
                rs.getString("source"),
                rs.getString("subject"),
                rs.getString("target_url"),
                R03CloudEventsModels.DATA_CONTENT_TYPE,
                rs.getString("payload_json"),
                rs.getString("payload_sha256"),
                rs.getString("hmac_signature"),
                rs.getString("status"),
                rs.getInt("attempt_count"),
                nextRetryTs == null ? null : nextRetryTs.toInstant(),
                rs.getLong("version"),
                rs.getBoolean("degraded_mode"),
                rs.getString("created_by"),
                createdTs == null ? Instant.EPOCH : createdTs.toInstant(),
                updatedTs == null ? Instant.EPOCH : updatedTs.toInstant());
    }

    private static DeliveryAttemptRecord mapDeliveryRow(ResultSet rs) throws SQLException {
        int rawStatus = rs.getInt("http_status");
        Integer httpStatus = rs.wasNull() ? null : rawStatus;
        Timestamp attemptedTs = rs.getTimestamp("attempted_at");
        return new DeliveryAttemptRecord(
                rs.getString("id"),
                rs.getString("outbox_id"),
                rs.getString("tenant_id"),
                rs.getInt("attempt_number"),
                httpStatus,
                rs.getString("outcome"),
                rs.getLong("latency_ms"),
                rs.getString("error_message"),
                rs.getString("attempted_by"),
                attemptedTs == null ? Instant.EPOCH : attemptedTs.toInstant());
    }

    private static UsageLedgerRecord mapUsageRow(ResultSet rs) throws SQLException {
        Timestamp recordedTs = rs.getTimestamp("recorded_at");
        return new UsageLedgerRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("principal_id"),
                rs.getString("operation"),
                rs.getString("outbox_id"),
                rs.getInt("status_code"),
                rs.getLong("latency_ms"),
                rs.getInt("payload_bytes"),
                rs.getBoolean("degraded_mode"),
                rs.getString("correlation_id"),
                recordedTs == null ? Instant.EPOCH : recordedTs.toInstant());
    }
}
