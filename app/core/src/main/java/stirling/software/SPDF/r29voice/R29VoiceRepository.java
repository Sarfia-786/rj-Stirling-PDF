package stirling.software.SPDF.r29voice;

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
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r29voice.R29VoiceModels.CloudEventEnvelope;
import stirling.software.SPDF.r29voice.R29VoiceModels.UsageLedgerRecord;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceJobRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for R43-F29 voice TTS jobs, cascading lifecycle events, and immutable
 * usage ledger, with a thread-safe {@link ConcurrentHashMap} fallback when no {@link DataSource}
 * bean is present.
 */
@Repository
public class R29VoiceRepository {

    public static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    public static final String CODE_VERSION_CONFLICT = "VERSION_CONFLICT";
    public static final String CODE_NOT_FOUND = "NOT_FOUND";

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    private final ConcurrentHashMap<String, VoiceJobRecord> jobsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> jobIdByTenantIdem = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<StoredEvent>> eventsByJobId =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> usageLedger =
            new CopyOnWriteArrayList<>();
    private final Object writeMonitor = new Object();

    public record StoredEvent(
            String id,
            String jobId,
            String tenantId,
            String eventType,
            String payloadJson,
            String correlationId,
            Instant occurredAt) {}

    public record InsertResult(VoiceJobRecord job, boolean replayed) {}

    @Autowired
    public R29VoiceRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public InsertResult insertOrReplay(VoiceJobRecord candidate) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        if (dataSource != null) {
            return insertOrReplayJdbc(candidate);
        }
        synchronized (writeMonitor) {
            String key = tenantIdemKey(candidate.tenantId(), candidate.idempotencyKey());
            String existingId = jobIdByTenantIdem.get(key);
            if (existingId != null) {
                VoiceJobRecord existing = jobsById.get(existingId);
                if (existing != null) {
                    if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                        return new InsertResult(existing, true);
                    }
                    throw new R29VoiceException(
                            409,
                            CODE_IDEMPOTENCY_CONFLICT,
                            "Idempotency-Key already used with a different payload for this tenant",
                            false);
                }
            }
            jobsById.put(candidate.id(), candidate);
            jobIdByTenantIdem.put(key, candidate.id());
            return new InsertResult(candidate, false);
        }
    }

    public Optional<VoiceJobRecord> findById(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return Optional.empty();
        }
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        VoiceJobRecord rec = jobsById.get(id);
        if (rec == null || !tenantId.equals(rec.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public List<VoiceJobRecord> findAllByTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        if (dataSource != null) {
            return findAllByTenantJdbc(tenantId);
        }
        return jobsById.values().stream()
                .filter(j -> tenantId.equals(j.tenantId()))
                .sorted(Comparator.comparing(VoiceJobRecord::createdAt).reversed())
                .toList();
    }

    public VoiceJobRecord updateWithOptimisticLock(VoiceJobRecord updated, long expectedVersion) {
        Objects.requireNonNull(updated, "updated must not be null");
        if (dataSource != null) {
            return updateWithOptimisticLockJdbc(updated, expectedVersion);
        }
        synchronized (writeMonitor) {
            VoiceJobRecord current = jobsById.get(updated.id());
            if (current == null || !updated.tenantId().equals(current.tenantId())) {
                throw new R29VoiceException(
                        404, CODE_NOT_FOUND, "Voice TTS job not found for tenant", false);
            }
            if (current.version() != expectedVersion) {
                throw new R29VoiceException(
                        409,
                        CODE_VERSION_CONFLICT,
                        "Optimistic lock version mismatch: expected "
                                + expectedVersion
                                + " but found "
                                + current.version(),
                        true);
            }
            jobsById.put(updated.id(), updated);
            return updated;
        }
    }

    public boolean deleteByIdCascade(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return false;
        }
        if (dataSource != null) {
            return deleteByIdCascadeJdbc(tenantId, id);
        }
        synchronized (writeMonitor) {
            VoiceJobRecord current = jobsById.get(id);
            if (current == null || !tenantId.equals(current.tenantId())) {
                return false;
            }
            jobsById.remove(id);
            jobIdByTenantIdem.remove(tenantIdemKey(current.tenantId(), current.idempotencyKey()));
            eventsByJobId.remove(id);
            return true;
        }
    }

    public void appendEvent(String jobId, CloudEventEnvelope envelope) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Objects.requireNonNull(envelope, "envelope must not be null");
        String payloadJson = serializeEventPayload(envelope.data());
        StoredEvent stored =
                new StoredEvent(
                        envelope.id() == null ? UUID.randomUUID().toString() : envelope.id(),
                        jobId,
                        envelope.tenantid(),
                        envelope.type(),
                        payloadJson,
                        envelope.correlationid(),
                        envelope.time() == null ? Instant.now() : envelope.time());
        if (dataSource != null) {
            appendEventJdbc(stored);
            return;
        }
        eventsByJobId.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>()).add(stored);
    }

    public List<StoredEvent> findEventsByJobId(String tenantId, String jobId) {
        if (tenantId == null || jobId == null) {
            return List.of();
        }
        if (dataSource != null) {
            return findEventsByJobIdJdbc(tenantId, jobId);
        }
        List<StoredEvent> list = eventsByJobId.get(jobId);
        if (list == null) {
            return List.of();
        }
        return list.stream()
                .filter(e -> tenantId.equals(e.tenantId()))
                .sorted(Comparator.comparing(StoredEvent::occurredAt))
                .toList();
    }

    public void appendUsage(UsageLedgerRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        if (dataSource != null) {
            appendUsageJdbc(record);
            return;
        }
        usageLedger.add(record);
    }

    public List<UsageLedgerRecord> findUsageByTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        if (dataSource != null) {
            return findUsageByTenantJdbc(tenantId);
        }
        return usageLedger.stream()
                .filter(u -> tenantId.equals(u.tenantId()))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    private InsertResult insertOrReplayJdbc(VoiceJobRecord candidate) {
        String findSql =
                "SELECT id, tenant_id, idempotency_key, text_content, locale, voice_id, speed_rate, "
                        + "ssml_mode, command_intent, audio_sha256, duration_ms, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_voice_tts_jobs_f29 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        String insertSql =
                "INSERT INTO rj_stirling_pdf_voice_tts_jobs_f29 "
                        + "(id, tenant_id, idempotency_key, text_content, locale, voice_id, speed_rate, "
                        + "ssml_mode, command_intent, audio_sha256, duration_ms, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            Optional<VoiceJobRecord> existingOpt =
                    querySingleByTenantIdem(
                            conn, findSql, candidate.tenantId(), candidate.idempotencyKey());
            if (existingOpt.isPresent()) {
                VoiceJobRecord existing = existingOpt.get();
                if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                    return new InsertResult(existing, true);
                }
                throw new R29VoiceException(
                        409,
                        CODE_IDEMPOTENCY_CONFLICT,
                        "Idempotency-Key already used with a different payload for this tenant",
                        false);
            }
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, candidate.id());
                ps.setString(2, candidate.tenantId());
                ps.setString(3, candidate.idempotencyKey());
                ps.setString(4, candidate.textContent());
                ps.setString(5, candidate.locale());
                ps.setString(6, candidate.voiceId());
                ps.setDouble(7, candidate.speedRate());
                ps.setBoolean(8, candidate.ssmlMode());
                ps.setString(9, candidate.commandIntent());
                ps.setString(10, candidate.audioSha256());
                ps.setLong(11, candidate.durationMs());
                ps.setString(12, candidate.status());
                ps.setString(13, candidate.payloadSha256());
                ps.setLong(14, candidate.version());
                ps.setString(15, candidate.createdBy());
                ps.setTimestamp(16, Timestamp.from(candidate.createdAt()));
                ps.setTimestamp(17, Timestamp.from(candidate.updatedAt()));
                ps.executeUpdate();
                return new InsertResult(candidate, false);
            } catch (SQLException insertEx) {
                Optional<VoiceJobRecord> raced =
                        querySingleByTenantIdem(
                                conn, findSql, candidate.tenantId(), candidate.idempotencyKey());
                if (raced.isPresent()) {
                    VoiceJobRecord existing = raced.get();
                    if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                        return new InsertResult(existing, true);
                    }
                    throw new R29VoiceException(
                            409,
                            CODE_IDEMPOTENCY_CONFLICT,
                            "Idempotency-Key already used with a different payload for this tenant",
                            false);
                }
                throw new IllegalStateException("Failed to insert voice TTS job", insertEx);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error inserting voice TTS job", ex);
        }
    }

    private Optional<VoiceJobRecord> querySingleByTenantIdem(
            Connection conn, String sql, String tenantId, String idempotencyKey)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapJobRow(rs)) : Optional.empty();
            }
        }
    }

    private Optional<VoiceJobRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, text_content, locale, voice_id, speed_rate, "
                        + "ssml_mode, command_intent, audio_sha256, duration_ms, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_voice_tts_jobs_f29 WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapJobRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find voice TTS job", ex);
        }
    }

    private List<VoiceJobRecord> findAllByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, text_content, locale, voice_id, speed_rate, "
                        + "ssml_mode, command_intent, audio_sha256, duration_ms, status, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_voice_tts_jobs_f29 WHERE tenant_id = ? "
                        + "ORDER BY created_at DESC";
        List<VoiceJobRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapJobRow(rs));
                }
            }
            return List.copyOf(results);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list voice TTS jobs", ex);
        }
    }

    private VoiceJobRecord updateWithOptimisticLockJdbc(
            VoiceJobRecord updated, long expectedVersion) {
        String sql =
                "UPDATE rj_stirling_pdf_voice_tts_jobs_f29 "
                        + "SET text_content = ?, locale = ?, voice_id = ?, speed_rate = ?, "
                        + "ssml_mode = ?, command_intent = ?, audio_sha256 = ?, duration_ms = ?, "
                        + "status = ?, payload_sha256 = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, updated.textContent());
            ps.setString(2, updated.locale());
            ps.setString(3, updated.voiceId());
            ps.setDouble(4, updated.speedRate());
            ps.setBoolean(5, updated.ssmlMode());
            ps.setString(6, updated.commandIntent());
            ps.setString(7, updated.audioSha256());
            ps.setLong(8, updated.durationMs());
            ps.setString(9, updated.status());
            ps.setString(10, updated.payloadSha256());
            ps.setLong(11, updated.version());
            ps.setTimestamp(12, Timestamp.from(updated.updatedAt()));
            ps.setString(13, updated.id());
            ps.setString(14, updated.tenantId());
            ps.setLong(15, expectedVersion);
            int affected = ps.executeUpdate();
            if (affected > 0) {
                return updated;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update voice TTS job", ex);
        }
        Optional<VoiceJobRecord> existing = findByIdJdbc(updated.tenantId(), updated.id());
        if (existing.isEmpty()) {
            throw new R29VoiceException(
                    404, CODE_NOT_FOUND, "Voice TTS job not found for tenant", false);
        }
        throw new R29VoiceException(
                409,
                CODE_VERSION_CONFLICT,
                "Optimistic lock version mismatch: expected "
                        + expectedVersion
                        + " but found "
                        + existing.get().version(),
                true);
    }

    private boolean deleteByIdCascadeJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_voice_tts_jobs_f29 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete voice TTS job", ex);
        }
    }

    private void appendEventJdbc(StoredEvent event) {
        String sql =
                "INSERT INTO rj_stirling_pdf_voice_tts_events_f29 "
                        + "(id, job_id, tenant_id, event_type, payload_json, correlation_id, occurred_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.id());
            ps.setString(2, event.jobId());
            ps.setString(3, event.tenantId());
            ps.setString(4, event.eventType());
            ps.setString(5, event.payloadJson());
            ps.setString(6, event.correlationId());
            ps.setTimestamp(7, Timestamp.from(event.occurredAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append voice TTS event", ex);
        }
    }

    private List<StoredEvent> findEventsByJobIdJdbc(String tenantId, String jobId) {
        String sql =
                "SELECT id, job_id, tenant_id, event_type, payload_json, correlation_id, occurred_at "
                        + "FROM rj_stirling_pdf_voice_tts_events_f29 "
                        + "WHERE tenant_id = ? AND job_id = ? ORDER BY occurred_at ASC";
        List<StoredEvent> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(
                            new StoredEvent(
                                    rs.getString("id"),
                                    rs.getString("job_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("event_type"),
                                    rs.getString("payload_json"),
                                    rs.getString("correlation_id"),
                                    rs.getTimestamp("occurred_at").toInstant()));
                }
            }
            return List.copyOf(results);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query voice TTS events", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord record) {
        String sql =
                "INSERT INTO rj_stirling_pdf_voice_tts_usage_f29 "
                        + "(id, tenant_id, job_id, principal_id, operation, locale, "
                        + "character_count, duration_ms, audio_sha256, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.jobId());
            ps.setString(4, record.principalId());
            ps.setString(5, record.operation());
            ps.setString(6, record.locale());
            ps.setInt(7, record.characterCount());
            ps.setLong(8, record.durationMs());
            ps.setString(9, record.audioSha256());
            ps.setTimestamp(10, Timestamp.from(record.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append voice TTS usage ledger record", ex);
        }
    }

    private List<UsageLedgerRecord> findUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, job_id, principal_id, operation, locale, "
                        + "character_count, duration_ms, audio_sha256, recorded_at "
                        + "FROM rj_stirling_pdf_voice_tts_usage_f29 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC";
        List<UsageLedgerRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("job_id"),
                                    rs.getString("principal_id"),
                                    rs.getString("operation"),
                                    rs.getString("locale"),
                                    rs.getInt("character_count"),
                                    rs.getLong("duration_ms"),
                                    rs.getString("audio_sha256"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return List.copyOf(results);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query voice TTS usage ledger", ex);
        }
    }

    private static VoiceJobRecord mapJobRow(ResultSet rs) throws SQLException {
        return new VoiceJobRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("text_content"),
                rs.getString("locale"),
                rs.getString("voice_id"),
                rs.getDouble("speed_rate"),
                rs.getBoolean("ssml_mode"),
                rs.getString("command_intent"),
                rs.getString("audio_sha256"),
                rs.getLong("duration_ms"),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String serializeEventPayload(Map<String, Object> data) {
        try {
            return objectMapper.writeValueAsString(data == null ? Map.of() : data);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize voice event payload", ex);
        }
    }

    private static String tenantIdemKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    /** Domain exception carrying exact HTTP status and machine-readable error code. */
    public static class R29VoiceException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R29VoiceException(
                int httpStatus, String errorCode, String message, boolean retryable) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.retryable = retryable;
        }

        public int getHttpStatus() {
            return httpStatus;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }
}
