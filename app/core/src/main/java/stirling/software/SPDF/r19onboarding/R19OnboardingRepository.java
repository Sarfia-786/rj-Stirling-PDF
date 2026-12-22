package stirling.software.SPDF.r19onboarding;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingEventRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingProgressRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Persistence repository for R43-F19 onboarding sessions, cascading events, and immutable usage
 * ledger. Uses JDBC prepared statements when a {@link DataSource} is configured, with a thread-safe
 * in-memory fallback for standalone unit tests.
 */
@Repository
public class R19OnboardingRepository {

    public static final class IdempotencyConflictException extends RuntimeException {
        public IdempotencyConflictException(String message) {
            super(message);
        }
    }

    public static final class VersionConflictException extends RuntimeException {
        public VersionConflictException(String message) {
            super(message);
        }
    }

    public record CreateResult(OnboardingProgressRecord record, boolean replayed) {}

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    private final Object memoryLock = new Object();
    private final ConcurrentHashMap<String, OnboardingProgressRecord> recordsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantAndIdempotency =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<OnboardingEventRecord>> eventsByOnboardingId =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<UsageLedgerRecord>>
            usageLedgerByTenant = new ConcurrentHashMap<>();

    @Autowired
    public R19OnboardingRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public R19OnboardingRepository(DataSource dataSource) {
        this(dataSource, new ObjectMapper());
    }

    public R19OnboardingRepository() {
        this(null, new ObjectMapper());
    }

    public CreateResult createIdempotent(
            OnboardingProgressRecord candidate, OnboardingEventRecord initialEvent) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        Objects.requireNonNull(initialEvent, "initialEvent must not be null");
        if (dataSource != null) {
            return createIdempotentJdbc(candidate, initialEvent);
        }
        return createIdempotentMemory(candidate, initialEvent);
    }

    public Optional<OnboardingProgressRecord> findById(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return Optional.empty();
        }
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        OnboardingProgressRecord rec = recordsById.get(id);
        if (rec == null || !tenantId.equals(rec.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public List<OnboardingProgressRecord> findAllByTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        if (dataSource != null) {
            return findAllByTenantJdbc(tenantId);
        }
        return recordsById.values().stream()
                .filter(r -> tenantId.equals(r.tenantId()))
                .sorted(Comparator.comparing(OnboardingProgressRecord::createdAt).reversed())
                .toList();
    }

    public Optional<OnboardingProgressRecord> advanceStageOptimistic(
            String tenantId,
            String id,
            long expectedVersion,
            String nextStage,
            int importedItemCount,
            Instant updatedAt,
            OnboardingEventRecord stageEvent) {
        if (dataSource != null) {
            return advanceStageOptimisticJdbc(
                    tenantId,
                    id,
                    expectedVersion,
                    nextStage,
                    importedItemCount,
                    updatedAt,
                    stageEvent);
        }
        return advanceStageOptimisticMemory(
                tenantId, id, expectedVersion, nextStage, importedItemCount, updatedAt, stageEvent);
    }

    public boolean deleteById(String tenantId, String id) {
        if (tenantId == null || id == null) {
            return false;
        }
        if (dataSource != null) {
            return deleteByIdJdbc(tenantId, id);
        }
        synchronized (memoryLock) {
            OnboardingProgressRecord existing = recordsById.get(id);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                return false;
            }
            recordsById.remove(id);
            idByTenantAndIdempotency.remove(
                    compositeIdempotencyKey(existing.tenantId(), existing.idempotencyKey()));
            eventsByOnboardingId.remove(id);
            return true;
        }
    }

    public List<OnboardingEventRecord> findEventsByOnboardingId(
            String tenantId, String onboardingId) {
        if (tenantId == null || onboardingId == null) {
            return List.of();
        }
        if (dataSource != null) {
            return findEventsByOnboardingIdJdbc(tenantId, onboardingId);
        }
        List<OnboardingEventRecord> events = eventsByOnboardingId.get(onboardingId);
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        synchronized (memoryLock) {
            return events.stream()
                    .filter(e -> tenantId.equals(e.tenantId()))
                    .sorted(Comparator.comparing(OnboardingEventRecord::occurredAt))
                    .toList();
        }
    }

    public UsageLedgerRecord appendUsage(UsageLedgerRecord entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        if (dataSource != null) {
            return appendUsageJdbc(entry);
        }
        usageLedgerByTenant
                .computeIfAbsent(entry.tenantId(), ignored -> new CopyOnWriteArrayList<>())
                .add(entry);
        return entry;
    }

    public List<UsageLedgerRecord> findUsageByTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        if (dataSource != null) {
            return findUsageByTenantJdbc(tenantId);
        }
        CopyOnWriteArrayList<UsageLedgerRecord> list = usageLedgerByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        return list.stream()
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    private CreateResult createIdempotentMemory(
            OnboardingProgressRecord candidate, OnboardingEventRecord initialEvent) {
        synchronized (memoryLock) {
            String key = compositeIdempotencyKey(candidate.tenantId(), candidate.idempotencyKey());
            String existingId = idByTenantAndIdempotency.get(key);
            if (existingId != null) {
                OnboardingProgressRecord existing = recordsById.get(existingId);
                if (existing != null) {
                    if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                        return new CreateResult(existing, true);
                    }
                    throw new IdempotencyConflictException(
                            "IDEMPOTENCY_CONFLICT: idempotency key already bound to a different payload");
                }
            }
            recordsById.put(candidate.id(), candidate);
            idByTenantAndIdempotency.put(key, candidate.id());
            List<OnboardingEventRecord> events = new ArrayList<>();
            events.add(initialEvent);
            eventsByOnboardingId.put(candidate.id(), events);
            return new CreateResult(candidate, false);
        }
    }

    private Optional<OnboardingProgressRecord> advanceStageOptimisticMemory(
            String tenantId,
            String id,
            long expectedVersion,
            String nextStage,
            int importedItemCount,
            Instant updatedAt,
            OnboardingEventRecord stageEvent) {
        synchronized (memoryLock) {
            OnboardingProgressRecord existing = recordsById.get(id);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                return Optional.empty();
            }
            if (existing.version() != expectedVersion) {
                throw new VersionConflictException(
                        "VERSION_CONFLICT: expected version "
                                + expectedVersion
                                + " but current version is "
                                + existing.version());
            }
            OnboardingProgressRecord updated =
                    new OnboardingProgressRecord(
                            existing.id(),
                            existing.tenantId(),
                            existing.idempotencyKey(),
                            existing.templateKey(),
                            existing.sourceFormat(),
                            nextStage,
                            existing.stepOrder(),
                            existing.templateSha256(),
                            importedItemCount,
                            existing.payloadSha256(),
                            existing.version() + 1L,
                            existing.createdBy(),
                            existing.createdAt(),
                            updatedAt);
            recordsById.put(id, updated);
            eventsByOnboardingId.computeIfAbsent(id, ignored -> new ArrayList<>()).add(stageEvent);
            return Optional.of(updated);
        }
    }

    private CreateResult createIdempotentJdbc(
            OnboardingProgressRecord candidate, OnboardingEventRecord initialEvent) {
        String selectExistingSql =
                "SELECT id, tenant_id, idempotency_key, template_key, source_format, current_stage, "
                        + "step_order_json, template_sha256, imported_item_count, payload_sha256, "
                        + "version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_onboarding_progress_f19 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        String insertProgressSql =
                "INSERT INTO rj_stirling_pdf_onboarding_progress_f19 "
                        + "(id, tenant_id, idempotency_key, template_key, source_format, current_stage, "
                        + "step_order_json, template_sha256, imported_item_count, payload_sha256, "
                        + "version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String insertEventSql =
                "INSERT INTO rj_stirling_pdf_onboarding_events_f19 "
                        + "(event_id, onboarding_id, tenant_id, event_type, from_stage, to_stage, "
                        + "cloudevent_json, actor_id, occurred_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<OnboardingProgressRecord> existing =
                        querySingleProgress(
                                conn,
                                selectExistingSql,
                                candidate.tenantId(),
                                candidate.idempotencyKey());
                if (existing.isPresent()) {
                    conn.commit();
                    if (existing.get().payloadSha256().equals(candidate.payloadSha256())) {
                        return new CreateResult(existing.get(), true);
                    }
                    throw new IdempotencyConflictException(
                            "IDEMPOTENCY_CONFLICT: idempotency key already bound to a different payload");
                }

                try (PreparedStatement ps = conn.prepareStatement(insertProgressSql)) {
                    ps.setString(1, candidate.id());
                    ps.setString(2, candidate.tenantId());
                    ps.setString(3, candidate.idempotencyKey());
                    ps.setString(4, candidate.templateKey());
                    ps.setString(5, candidate.sourceFormat());
                    ps.setString(6, candidate.currentStage());
                    ps.setString(7, serializeStepOrder(candidate.stepOrder()));
                    ps.setString(8, candidate.templateSha256());
                    ps.setInt(9, candidate.importedItemCount());
                    ps.setString(10, candidate.payloadSha256());
                    ps.setLong(11, candidate.version());
                    ps.setString(12, candidate.createdBy());
                    ps.setTimestamp(13, Timestamp.from(candidate.createdAt()));
                    ps.setTimestamp(14, Timestamp.from(candidate.updatedAt()));
                    ps.executeUpdate();
                }

                insertEventJdbc(conn, insertEventSql, initialEvent);
                conn.commit();
                return new CreateResult(candidate, false);
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    Optional<OnboardingProgressRecord> raced =
                            querySingleProgress(
                                    conn,
                                    selectExistingSql,
                                    candidate.tenantId(),
                                    candidate.idempotencyKey());
                    if (raced.isPresent()) {
                        if (raced.get().payloadSha256().equals(candidate.payloadSha256())) {
                            return new CreateResult(raced.get(), true);
                        }
                        throw new IdempotencyConflictException(
                                "IDEMPOTENCY_CONFLICT: idempotency key already bound to a different payload");
                    }
                }
                throw new IllegalStateException("Failed to persist onboarding session", ex);
            } catch (RuntimeException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error creating onboarding session", ex);
        }
    }

    private Optional<OnboardingProgressRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, template_key, source_format, current_stage, "
                        + "step_order_json, template_sha256, imported_item_count, payload_sha256, "
                        + "version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_onboarding_progress_f19 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection()) {
            return querySingleProgress(conn, sql, tenantId, id);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load onboarding session", ex);
        }
    }

    private List<OnboardingProgressRecord> findAllByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, template_key, source_format, current_stage, "
                        + "step_order_json, template_sha256, imported_item_count, payload_sha256, "
                        + "version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_onboarding_progress_f19 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<OnboardingProgressRecord> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapProgressRow(rs));
                }
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list onboarding sessions", ex);
        }
    }

    private Optional<OnboardingProgressRecord> advanceStageOptimisticJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            String nextStage,
            int importedItemCount,
            Instant updatedAt,
            OnboardingEventRecord stageEvent) {
        String updateSql =
                "UPDATE rj_stirling_pdf_onboarding_progress_f19 "
                        + "SET current_stage = ?, imported_item_count = ?, version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        String selectSql =
                "SELECT id, tenant_id, idempotency_key, template_key, source_format, current_stage, "
                        + "step_order_json, template_sha256, imported_item_count, payload_sha256, "
                        + "version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_onboarding_progress_f19 "
                        + "WHERE tenant_id = ? AND id = ?";
        String insertEventSql =
                "INSERT INTO rj_stirling_pdf_onboarding_events_f19 "
                        + "(event_id, onboarding_id, tenant_id, event_type, from_stage, to_stage, "
                        + "cloudevent_json, actor_id, occurred_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, nextStage);
                    ps.setInt(2, importedItemCount);
                    ps.setTimestamp(3, Timestamp.from(updatedAt));
                    ps.setString(4, id);
                    ps.setString(5, tenantId);
                    ps.setLong(6, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }

                if (updatedRows == 0) {
                    Optional<OnboardingProgressRecord> existing =
                            querySingleProgress(conn, selectSql, tenantId, id);
                    conn.rollback();
                    if (existing.isPresent()) {
                        throw new VersionConflictException(
                                "VERSION_CONFLICT: expected version "
                                        + expectedVersion
                                        + " but current version is "
                                        + existing.get().version());
                    }
                    return Optional.empty();
                }

                insertEventJdbc(conn, insertEventSql, stageEvent);
                Optional<OnboardingProgressRecord> updated =
                        querySingleProgress(conn, selectSql, tenantId, id);
                conn.commit();
                return updated;
            } catch (RuntimeException | SQLException ex) {
                conn.rollback();
                if (ex instanceof RuntimeException runtimeEx) {
                    throw runtimeEx;
                }
                throw new IllegalStateException("Failed to advance onboarding stage", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error advancing onboarding stage", ex);
        }
    }

    private boolean deleteByIdJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_onboarding_progress_f19 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete onboarding session", ex);
        }
    }

    private List<OnboardingEventRecord> findEventsByOnboardingIdJdbc(
            String tenantId, String onboardingId) {
        String sql =
                "SELECT event_id, onboarding_id, tenant_id, event_type, from_stage, to_stage, "
                        + "cloudevent_json, actor_id, occurred_at "
                        + "FROM rj_stirling_pdf_onboarding_events_f19 "
                        + "WHERE tenant_id = ? AND onboarding_id = ? ORDER BY occurred_at ASC";
        List<OnboardingEventRecord> events = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, onboardingId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(
                            new OnboardingEventRecord(
                                    rs.getString("event_id"),
                                    rs.getString("onboarding_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("event_type"),
                                    rs.getString("from_stage"),
                                    rs.getString("to_stage"),
                                    rs.getString("cloudevent_json"),
                                    rs.getString("actor_id"),
                                    rs.getTimestamp("occurred_at").toInstant()));
                }
            }
            return List.copyOf(events);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query onboarding events", ex);
        }
    }

    private UsageLedgerRecord appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_onboarding_usage_f19 "
                        + "(ledger_id, tenant_id, onboarding_id, operation, actor_id, "
                        + "imported_item_count, latency_ms, http_status, correlation_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.ledgerId());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.onboardingId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.actorId());
            ps.setInt(6, entry.importedItemCount());
            ps.setLong(7, entry.latencyMs());
            ps.setInt(8, entry.httpStatus());
            ps.setString(9, entry.correlationId());
            ps.setTimestamp(10, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
            return entry;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append onboarding usage ledger", ex);
        }
    }

    private List<UsageLedgerRecord> findUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT ledger_id, tenant_id, onboarding_id, operation, actor_id, "
                        + "imported_item_count, latency_ms, http_status, correlation_id, recorded_at "
                        + "FROM rj_stirling_pdf_onboarding_usage_f19 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC";
        List<UsageLedgerRecord> entries = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(
                            new UsageLedgerRecord(
                                    rs.getString("ledger_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("onboarding_id"),
                                    rs.getString("operation"),
                                    rs.getString("actor_id"),
                                    rs.getInt("imported_item_count"),
                                    rs.getLong("latency_ms"),
                                    rs.getInt("http_status"),
                                    rs.getString("correlation_id"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return List.copyOf(entries);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query onboarding usage ledger", ex);
        }
    }

    private Optional<OnboardingProgressRecord> querySingleProgress(
            Connection conn, String sql, String param1, String param2) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param1);
            ps.setString(2, param2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapProgressRow(rs));
            }
        }
    }

    private OnboardingProgressRecord mapProgressRow(ResultSet rs) throws SQLException {
        return new OnboardingProgressRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("template_key"),
                rs.getString("source_format"),
                rs.getString("current_stage"),
                deserializeStepOrder(rs.getString("step_order_json")),
                rs.getString("template_sha256"),
                rs.getInt("imported_item_count"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private void insertEventJdbc(Connection conn, String sql, OnboardingEventRecord event)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.eventId());
            ps.setString(2, event.onboardingId());
            ps.setString(3, event.tenantId());
            ps.setString(4, event.eventType());
            ps.setString(5, event.fromStage());
            ps.setString(6, event.toStage());
            ps.setString(7, event.cloudEventJson());
            ps.setString(8, event.actorId());
            ps.setTimestamp(9, Timestamp.from(event.occurredAt()));
            ps.executeUpdate();
        }
    }

    private String serializeStepOrder(List<String> stepOrder) {
        try {
            return objectMapper.writeValueAsString(stepOrder);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize step order", ex);
        }
    }

    private List<String> deserializeStepOrder(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.isArray()) {
                return List.of();
            }
            List<String> order = new ArrayList<>();
            for (JsonNode node : root) {
                if (node.isString()) {
                    order.add(node.asString());
                }
            }
            return List.copyOf(order);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize step order", ex);
        }
    }

    private static String compositeIdempotencyKey(String tenantId, String idempotencyKey) {
        return tenantId + "\u0000" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        return state != null && state.startsWith("23");
    }
}
