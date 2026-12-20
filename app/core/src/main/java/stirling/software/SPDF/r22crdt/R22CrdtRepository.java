package stirling.software.SPDF.r22crdt;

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
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r22crdt.R22CrdtModels.CrdtDeltaRecord;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CrdtSnapshotRecord;
import stirling.software.SPDF.r22crdt.R22CrdtModels.PresenceUpdate;
import stirling.software.SPDF.r22crdt.R22CrdtModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for R43-F22 CRDT snapshots, cascading deltas, and immutable usage ledger,
 * with a thread-safe {@link ConcurrentHashMap} fallback for no-DataSource unit tests.
 */
@Repository
public class R22CrdtRepository {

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

    public static final class SnapshotNotFoundException extends RuntimeException {
        public SnapshotNotFoundException(String message) {
            super(message);
        }
    }

    public record InsertOrReplayResult(CrdtSnapshotRecord record, boolean replayed) {}

    private static final TypeReference<TreeMap<String, Long>> VECTOR_TYPE =
            new TypeReference<>() {};
    private static final TypeReference<List<PresenceUpdate>> PRESENCE_LIST_TYPE =
            new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    // Thread-safe in-memory fallback structures when DataSource is not configured
    private final ConcurrentHashMap<String, CrdtSnapshotRecord> snapshotsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idempotencyIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<CrdtDeltaRecord>>
            deltasBySnapshot = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> usageLedger =
            new CopyOnWriteArrayList<>();

    @Autowired
    public R22CrdtRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public InsertOrReplayResult insertSnapshotIdempotent(CrdtSnapshotRecord candidate) {
        if (dataSource != null) {
            return insertSnapshotJdbc(candidate);
        }
        return insertSnapshotInMemory(candidate);
    }

    public List<CrdtSnapshotRecord> listSnapshotsByTenant(String tenantId) {
        if (dataSource != null) {
            return listSnapshotsJdbc(tenantId);
        }
        List<CrdtSnapshotRecord> result = new ArrayList<>();
        for (CrdtSnapshotRecord rec : snapshotsById.values()) {
            if (tenantId.equals(rec.tenantId())) {
                result.add(rec);
            }
        }
        result.sort(Comparator.comparing(CrdtSnapshotRecord::createdAt).reversed());
        return result;
    }

    public Optional<CrdtSnapshotRecord> findSnapshot(String tenantId, String snapshotId) {
        if (dataSource != null) {
            return findSnapshotJdbc(tenantId, snapshotId);
        }
        CrdtSnapshotRecord rec = snapshotsById.get(snapshotId);
        if (rec == null || !tenantId.equals(rec.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public CrdtSnapshotRecord updateSnapshotAndRecordDelta(
            CrdtSnapshotRecord updated, long expectedVersion, CrdtDeltaRecord delta) {
        if (dataSource != null) {
            return updateSnapshotAndRecordDeltaJdbc(updated, expectedVersion, delta);
        }
        return updateSnapshotAndRecordDeltaInMemory(updated, expectedVersion, delta);
    }

    public boolean deleteSnapshot(String tenantId, String snapshotId) {
        if (dataSource != null) {
            return deleteSnapshotJdbc(tenantId, snapshotId);
        }
        return deleteSnapshotInMemory(tenantId, snapshotId);
    }

    public List<CrdtDeltaRecord> listDeltasBySnapshot(String tenantId, String snapshotId) {
        if (dataSource != null) {
            return listDeltasJdbc(tenantId, snapshotId);
        }
        CopyOnWriteArrayList<CrdtDeltaRecord> list = deltasBySnapshot.get(snapshotId);
        if (list == null) {
            return List.of();
        }
        List<CrdtDeltaRecord> filtered = new ArrayList<>();
        for (CrdtDeltaRecord d : list) {
            if (tenantId.equals(d.tenantId())) {
                filtered.add(d);
            }
        }
        return filtered;
    }

    public void appendUsage(UsageLedgerRecord entry) {
        if (dataSource != null) {
            appendUsageJdbc(entry);
            return;
        }
        usageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsageByTenant(String tenantId) {
        if (dataSource != null) {
            return listUsageJdbc(tenantId);
        }
        List<UsageLedgerRecord> out = new ArrayList<>();
        for (UsageLedgerRecord rec : usageLedger) {
            if (tenantId.equals(rec.tenantId())) {
                out.add(rec);
            }
        }
        out.sort(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed());
        return out;
    }

    // --- In-memory fallback implementations ---

    private synchronized InsertOrReplayResult insertSnapshotInMemory(CrdtSnapshotRecord candidate) {
        String idemCompositeKey =
                compositeIdemKey(candidate.tenantId(), candidate.idempotencyKey());
        String existingId = idempotencyIndex.get(idemCompositeKey);
        if (existingId != null) {
            CrdtSnapshotRecord existing = snapshotsById.get(existingId);
            if (existing != null) {
                if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                    return new InsertOrReplayResult(existing, true);
                }
                throw new IdempotencyConflictException(
                        "IDEMPOTENCY_CONFLICT: idempotency key already used with divergent payload");
            }
        }
        snapshotsById.put(candidate.id(), candidate);
        idempotencyIndex.put(idemCompositeKey, candidate.id());
        deltasBySnapshot.putIfAbsent(candidate.id(), new CopyOnWriteArrayList<>());
        return new InsertOrReplayResult(candidate, false);
    }

    private synchronized CrdtSnapshotRecord updateSnapshotAndRecordDeltaInMemory(
            CrdtSnapshotRecord updated, long expectedVersion, CrdtDeltaRecord delta) {
        CrdtSnapshotRecord existing = snapshotsById.get(updated.id());
        if (existing == null || !existing.tenantId().equals(updated.tenantId())) {
            throw new SnapshotNotFoundException("Snapshot not found: " + updated.id());
        }
        if (existing.version() != expectedVersion) {
            throw new VersionConflictException(
                    "VERSION_CONFLICT: expected version "
                            + expectedVersion
                            + " but current version is "
                            + existing.version());
        }
        snapshotsById.put(updated.id(), updated);
        deltasBySnapshot
                .computeIfAbsent(updated.id(), k -> new CopyOnWriteArrayList<>())
                .add(delta);
        return updated;
    }

    private synchronized boolean deleteSnapshotInMemory(String tenantId, String snapshotId) {
        CrdtSnapshotRecord existing = snapshotsById.get(snapshotId);
        if (existing == null || !tenantId.equals(existing.tenantId())) {
            return false;
        }
        snapshotsById.remove(snapshotId);
        idempotencyIndex.remove(compositeIdemKey(tenantId, existing.idempotencyKey()));
        deltasBySnapshot.remove(snapshotId);
        return true;
    }

    private static String compositeIdemKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }

    // --- JDBC implementations ---

    private InsertOrReplayResult insertSnapshotJdbc(CrdtSnapshotRecord candidate) {
        String insertSql =
                "INSERT INTO rj_stirling_pdf_collab_crdt_snapshots_f22 "
                        + "(id, tenant_id, idempotency_key, document_id, room_name, "
                        + "state_vector_json, snapshot_sha256, lamport_clock, active_editors_json, "
                        + "status, degraded_mode, payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            Optional<CrdtSnapshotRecord> existingOpt =
                    findByIdempotencyKeyJdbc(
                            conn, candidate.tenantId(), candidate.idempotencyKey());
            if (existingOpt.isPresent()) {
                CrdtSnapshotRecord existing = existingOpt.get();
                if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                    return new InsertOrReplayResult(existing, true);
                }
                throw new IdempotencyConflictException(
                        "IDEMPOTENCY_CONFLICT: idempotency key already used with divergent payload");
            }
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, candidate.id());
                ps.setString(2, candidate.tenantId());
                ps.setString(3, candidate.idempotencyKey());
                ps.setString(4, candidate.documentId());
                ps.setString(5, candidate.roomName());
                ps.setString(6, serializeJson(candidate.stateVector()));
                ps.setString(7, candidate.snapshotSha256());
                ps.setLong(8, candidate.lamportClock());
                ps.setString(9, serializeJson(candidate.activeEditors()));
                ps.setString(10, candidate.status());
                ps.setBoolean(11, candidate.degradedMode());
                ps.setString(12, candidate.payloadSha256());
                ps.setLong(13, candidate.version());
                ps.setString(14, candidate.createdBy());
                ps.setTimestamp(15, Timestamp.from(candidate.createdAt()));
                ps.setTimestamp(16, Timestamp.from(candidate.updatedAt()));
                ps.executeUpdate();
                return new InsertOrReplayResult(candidate, false);
            } catch (SQLException insertEx) {
                // Handle concurrent unique constraint race cleanly
                Optional<CrdtSnapshotRecord> raced =
                        findByIdempotencyKeyJdbc(
                                conn, candidate.tenantId(), candidate.idempotencyKey());
                if (raced.isPresent()) {
                    CrdtSnapshotRecord existing = raced.get();
                    if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                        return new InsertOrReplayResult(existing, true);
                    }
                    throw new IdempotencyConflictException(
                            "IDEMPOTENCY_CONFLICT: idempotency key already used with divergent payload");
                }
                throw new IllegalStateException("Failed to insert CRDT snapshot", insertEx);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error inserting CRDT snapshot", ex);
        }
    }

    private Optional<CrdtSnapshotRecord> findByIdempotencyKeyJdbc(
            Connection conn, String tenantId, String idempotencyKey) throws SQLException {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_id, room_name, "
                        + "state_vector_json, snapshot_sha256, lamport_clock, active_editors_json, "
                        + "status, degraded_mode, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_collab_crdt_snapshots_f22 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapSnapshotRow(rs));
            }
        }
    }

    private List<CrdtSnapshotRecord> listSnapshotsJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_id, room_name, "
                        + "state_vector_json, snapshot_sha256, lamport_clock, active_editors_json, "
                        + "status, degraded_mode, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_collab_crdt_snapshots_f22 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<CrdtSnapshotRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapSnapshotRow(rs));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error listing CRDT snapshots", ex);
        }
    }

    private Optional<CrdtSnapshotRecord> findSnapshotJdbc(String tenantId, String snapshotId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, document_id, room_name, "
                        + "state_vector_json, snapshot_sha256, lamport_clock, active_editors_json, "
                        + "status, degraded_mode, payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_collab_crdt_snapshots_f22 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, snapshotId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapSnapshotRow(rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error finding CRDT snapshot", ex);
        }
    }

    private CrdtSnapshotRecord updateSnapshotAndRecordDeltaJdbc(
            CrdtSnapshotRecord updated, long expectedVersion, CrdtDeltaRecord delta) {
        String updateSql =
                "UPDATE rj_stirling_pdf_collab_crdt_snapshots_f22 "
                        + "SET state_vector_json = ?, snapshot_sha256 = ?, lamport_clock = ?, "
                        + "active_editors_json = ?, status = ?, degraded_mode = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        String insertDeltaSql =
                "INSERT INTO rj_stirling_pdf_collab_crdt_deltas_f22 "
                        + "(id, snapshot_id, tenant_id, client_id, delta_vector_json, "
                        + "lamport_clock, snapshot_sha256, applied_by, applied_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, serializeJson(updated.stateVector()));
                    ps.setString(2, updated.snapshotSha256());
                    ps.setLong(3, updated.lamportClock());
                    ps.setString(4, serializeJson(updated.activeEditors()));
                    ps.setString(5, updated.status());
                    ps.setBoolean(6, updated.degradedMode());
                    ps.setLong(7, updated.version());
                    ps.setTimestamp(8, Timestamp.from(updated.updatedAt()));
                    ps.setString(9, updated.id());
                    ps.setString(10, updated.tenantId());
                    ps.setLong(11, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }
                if (updatedRows == 0) {
                    conn.rollback();
                    Optional<CrdtSnapshotRecord> current =
                            findSnapshotJdbc(updated.tenantId(), updated.id());
                    if (current.isEmpty()) {
                        throw new SnapshotNotFoundException("Snapshot not found: " + updated.id());
                    }
                    throw new VersionConflictException(
                            "VERSION_CONFLICT: expected version "
                                    + expectedVersion
                                    + " but current version is "
                                    + current.get().version());
                }
                try (PreparedStatement deltaPs = conn.prepareStatement(insertDeltaSql)) {
                    deltaPs.setString(1, delta.id());
                    deltaPs.setString(2, delta.snapshotId());
                    deltaPs.setString(3, delta.tenantId());
                    deltaPs.setString(4, delta.clientId());
                    deltaPs.setString(5, serializeJson(delta.deltaVector()));
                    deltaPs.setLong(6, delta.lamportClock());
                    deltaPs.setString(7, delta.snapshotSha256());
                    deltaPs.setString(8, delta.appliedBy());
                    deltaPs.setTimestamp(9, Timestamp.from(delta.appliedAt()));
                    deltaPs.executeUpdate();
                }
                conn.commit();
                return updated;
            } catch (RuntimeException ex) {
                conn.rollback();
                throw ex;
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to update CRDT snapshot and delta", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error updating CRDT snapshot", ex);
        }
    }

    private boolean deleteSnapshotJdbc(String tenantId, String snapshotId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_collab_crdt_snapshots_f22 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, snapshotId);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error deleting CRDT snapshot", ex);
        }
    }

    private List<CrdtDeltaRecord> listDeltasJdbc(String tenantId, String snapshotId) {
        String sql =
                "SELECT id, snapshot_id, tenant_id, client_id, delta_vector_json, "
                        + "lamport_clock, snapshot_sha256, applied_by, applied_at "
                        + "FROM rj_stirling_pdf_collab_crdt_deltas_f22 "
                        + "WHERE tenant_id = ? AND snapshot_id = ? ORDER BY applied_at ASC";
        List<CrdtDeltaRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new CrdtDeltaRecord(
                                    rs.getString("id"),
                                    rs.getString("snapshot_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("client_id"),
                                    deserializeVector(rs.getString("delta_vector_json")),
                                    rs.getLong("lamport_clock"),
                                    rs.getString("snapshot_sha256"),
                                    rs.getString("applied_by"),
                                    toInstant(rs.getTimestamp("applied_at"))));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error listing CRDT deltas", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_collab_crdt_usage_f22 "
                        + "(id, tenant_id, principal_id, snapshot_id, operation, "
                        + "delta_ops_count, active_editor_count, payload_bytes, event_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.principalId());
            ps.setString(4, entry.snapshotId());
            ps.setString(5, entry.operation());
            ps.setInt(6, entry.deltaOpsCount());
            ps.setInt(7, entry.activeEditorCount());
            ps.setLong(8, entry.payloadBytes());
            ps.setString(9, entry.eventId());
            ps.setTimestamp(10, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error appending CRDT usage ledger", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, principal_id, snapshot_id, operation, "
                        + "delta_ops_count, active_editor_count, payload_bytes, event_id, recorded_at "
                        + "FROM rj_stirling_pdf_collab_crdt_usage_f22 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at DESC";
        List<UsageLedgerRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("principal_id"),
                                    rs.getString("snapshot_id"),
                                    rs.getString("operation"),
                                    rs.getInt("delta_ops_count"),
                                    rs.getInt("active_editor_count"),
                                    rs.getLong("payload_bytes"),
                                    rs.getString("event_id"),
                                    toInstant(rs.getTimestamp("recorded_at"))));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error listing CRDT usage ledger", ex);
        }
    }

    private CrdtSnapshotRecord mapSnapshotRow(ResultSet rs) throws SQLException {
        return new CrdtSnapshotRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("document_id"),
                rs.getString("room_name"),
                deserializeVector(rs.getString("state_vector_json")),
                rs.getString("snapshot_sha256"),
                rs.getLong("lamport_clock"),
                deserializePresence(rs.getString("active_editors_json")),
                rs.getString("status"),
                rs.getBoolean("degraded_mode"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON payload", ex);
        }
    }

    private Map<String, Long> deserializeVector(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, VECTOR_TYPE);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize CRDT state vector", ex);
        }
    }

    private List<PresenceUpdate> deserializePresence(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, PRESENCE_LIST_TYPE);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize presence list", ex);
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }
}
