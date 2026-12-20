package stirling.software.SPDF.airgapped;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedAuditTransition;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedPolicyRecord;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PluginManifest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PolicyConflictException;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PolicyNotFoundException;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.ProvisionOutcome;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for air-gapped Keycloak/ReBAC policy state and audit chains. Automatically
 * initializes DDL on first active connection and maintains a thread-safe in-memory store when no
 * DataSource bean is active in unit tests.
 */
@Repository
public class AirGappedKeycloakRepository {

    public static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_PAYLOAD_CONFLICT";
    public static final String CODE_VERSION_CONFLICT = "OPTIMISTIC_LOCK_CONFLICT";
    public static final String CODE_POLICY_NOT_FOUND = "POLICY_NOT_FOUND";

    private static final String DDL_STATE_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f08_state_f08 (
                id VARCHAR(64) PRIMARY KEY,
                tenant_id VARCHAR(128) NOT NULL,
                idempotency_key VARCHAR(128) NOT NULL,
                payload_sha256 VARCHAR(64) NOT NULL,
                state VARCHAR(32) NOT NULL,
                version BIGINT NOT NULL,
                realm_name VARCHAR(128) NOT NULL,
                abi_version VARCHAR(16) NOT NULL,
                policy_digest VARCHAR(64) NOT NULL,
                audit_checksum VARCHAR(64) NOT NULL,
                degraded_fallback_used BOOLEAN NOT NULL DEFAULT FALSE,
                latency_ms BIGINT NOT NULL DEFAULT 0,
                manifest_json TEXT,
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                CONSTRAINT uq_rj_stirling_pdf_core_f08_tenant_idem UNIQUE (tenant_id, idempotency_key)
            )
            """;

    private static final String DDL_AUDIT_TABLE =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_core_f08_audit_f08 (
                id VARCHAR(64) PRIMARY KEY,
                policy_id VARCHAR(64) NOT NULL,
                tenant_id VARCHAR(128) NOT NULL,
                sequence_num INT NOT NULL,
                from_state VARCHAR(32) NOT NULL,
                to_state VARCHAR(32) NOT NULL,
                actor_id VARCHAR(128) NOT NULL,
                event_type VARCHAR(128) NOT NULL,
                reason VARCHAR(512),
                prev_checksum VARCHAR(64) NOT NULL,
                checksum VARCHAR(64) NOT NULL,
                occurred_at TIMESTAMP NOT NULL,
                CONSTRAINT fk_rj_stirling_pdf_core_f08_audit_policy
                    FOREIGN KEY (policy_id)
                    REFERENCES rj_stirling_pdf_core_f08_state_f08 (id)
                    ON DELETE CASCADE
            )
            """;

    private record PersistedManifestPayload(
            List<PluginManifest> plugins, List<String> topologicalOrder) {}

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean ddlInitialized = new AtomicBoolean(false);
    private final ReentrantLock writeLock = new ReentrantLock();

    private final ConcurrentHashMap<String, AirGappedPolicyRecord> policiesById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantAndKey = new ConcurrentHashMap<>();
    private final Set<String> deletedPolicyIds = ConcurrentHashMap.newKeySet();

    @Autowired
    public AirGappedKeycloakRepository(
            ObjectProvider<DataSource> dataSourceProvider, ObjectMapper objectMapper) {
        this.dataSource = dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public AirGappedKeycloakRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public ProvisionOutcome saveIdempotent(AirGappedPolicyRecord candidate) {
        writeLock.lock();
        try {
            String compositeKey = compositeKey(candidate.tenantId(), candidate.idempotencyKey());
            Optional<AirGappedPolicyRecord> existingOpt =
                    findByTenantAndIdempotencyKeyInternal(
                            candidate.tenantId(), candidate.idempotencyKey());

            if (existingOpt.isPresent()) {
                AirGappedPolicyRecord existing = existingOpt.get();
                if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                    return new ProvisionOutcome(existing, true);
                }
                throw new PolicyConflictException(
                        CODE_IDEMPOTENCY_CONFLICT,
                        "Idempotency key already bound to a different payload for tenant "
                                + candidate.tenantId());
            }

            if (dataSource != null) {
                insertIntoDatabase(candidate);
            }

            deletedPolicyIds.remove(candidate.id());
            policiesById.put(candidate.id(), candidate);
            idByTenantAndKey.put(compositeKey, candidate.id());
            return new ProvisionOutcome(candidate, false);
        } finally {
            writeLock.unlock();
        }
    }

    public Optional<AirGappedPolicyRecord> findById(String tenantId, String policyId) {
        if (policyId == null || policyId.isBlank() || deletedPolicyIds.contains(policyId)) {
            return Optional.empty();
        }
        if (dataSource != null) {
            Optional<AirGappedPolicyRecord> dbRecord = selectFromDatabaseById(tenantId, policyId);
            if (dbRecord.isPresent()) {
                AirGappedPolicyRecord rec = dbRecord.get();
                policiesById.put(rec.id(), rec);
                idByTenantAndKey.put(compositeKey(rec.tenantId(), rec.idempotencyKey()), rec.id());
                return dbRecord;
            }
            return Optional.empty();
        }
        AirGappedPolicyRecord local = policiesById.get(policyId);
        if (local == null || !local.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(local);
    }

    public AirGappedPolicyRecord updateWithOptimisticLock(
            AirGappedPolicyRecord updated,
            AirGappedAuditTransition newTransition,
            long expectedVersion) {
        writeLock.lock();
        try {
            Optional<AirGappedPolicyRecord> currentOpt = findById(updated.tenantId(), updated.id());
            if (currentOpt.isEmpty()) {
                throw new PolicyNotFoundException(
                        CODE_POLICY_NOT_FOUND, "Policy not found: " + updated.id());
            }
            AirGappedPolicyRecord current = currentOpt.get();
            if (current.version() != expectedVersion) {
                throw new PolicyConflictException(
                        CODE_VERSION_CONFLICT,
                        "Expected version "
                                + expectedVersion
                                + " does not match current version "
                                + current.version());
            }

            if (dataSource != null) {
                updateInDatabase(updated, newTransition, expectedVersion);
            }

            policiesById.put(updated.id(), updated);
            return updated;
        } finally {
            writeLock.unlock();
        }
    }

    public boolean deleteCascade(String tenantId, String policyId) {
        writeLock.lock();
        try {
            Optional<AirGappedPolicyRecord> existingOpt = findById(tenantId, policyId);
            if (existingOpt.isEmpty()) {
                return false;
            }
            AirGappedPolicyRecord existing = existingOpt.get();

            if (dataSource != null) {
                deleteFromDatabase(tenantId, policyId);
            }

            policiesById.remove(policyId);
            idByTenantAndKey.remove(compositeKey(existing.tenantId(), existing.idempotencyKey()));
            deletedPolicyIds.add(policyId);
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    public long countActivePolicies(String tenantId) {
        if (dataSource != null) {
            ensureDdl();
            String sql =
                    "SELECT COUNT(*) FROM rj_stirling_pdf_core_f08_state_f08 "
                            + "WHERE tenant_id = ? AND state <> 'REVOKED'";
            try (Connection conn = dataSource.getConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to count active policies", ex);
            }
        }
        return policiesById.values().stream()
                .filter(p -> p.tenantId().equals(tenantId) && !"REVOKED".equals(p.state()))
                .count();
    }

    private Optional<AirGappedPolicyRecord> findByTenantAndIdempotencyKeyInternal(
            String tenantId, String idempotencyKey) {
        if (dataSource != null) {
            ensureDdl();
            String sql =
                    "SELECT id FROM rj_stirling_pdf_core_f08_state_f08 "
                            + "WHERE tenant_id = ? AND idempotency_key = ?";
            try (Connection conn = dataSource.getConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, tenantId);
                ps.setString(2, idempotencyKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return selectFromDatabaseById(tenantId, rs.getString("id"));
                    }
                }
                return Optional.empty();
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to query idempotency key", ex);
            }
        }
        String existingId = idByTenantAndKey.get(compositeKey(tenantId, idempotencyKey));
        if (existingId == null || deletedPolicyIds.contains(existingId)) {
            return Optional.empty();
        }
        return Optional.ofNullable(policiesById.get(existingId));
    }

    private void ensureDdl() {
        if (dataSource == null || ddlInitialized.get()) {
            return;
        }
        synchronized (ddlInitialized) {
            if (ddlInitialized.get()) {
                return;
            }
            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute(DDL_STATE_TABLE);
                stmt.execute(DDL_AUDIT_TABLE);
                ddlInitialized.set(true);
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to initialize F08 DDL", ex);
            }
        }
    }

    private void insertIntoDatabase(AirGappedPolicyRecord record) {
        ensureDdl();
        String insertStateSql =
                "INSERT INTO rj_stirling_pdf_core_f08_state_f08 ("
                        + "id, tenant_id, idempotency_key, payload_sha256, state, version, "
                        + "realm_name, abi_version, policy_digest, audit_checksum, "
                        + "degraded_fallback_used, latency_ms, manifest_json, created_at, updated_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String insertAuditSql =
                "INSERT INTO rj_stirling_pdf_core_f08_audit_f08 ("
                        + "id, policy_id, tenant_id, sequence_num, from_state, to_state, "
                        + "actor_id, event_type, reason, prev_checksum, checksum, occurred_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(insertStateSql)) {
                    ps.setString(1, record.id());
                    ps.setString(2, record.tenantId());
                    ps.setString(3, record.idempotencyKey());
                    ps.setString(4, record.payloadSha256());
                    ps.setString(5, record.state());
                    ps.setLong(6, record.version());
                    ps.setString(7, record.realmName());
                    ps.setString(8, record.abiVersion());
                    ps.setString(9, record.policyDigest());
                    ps.setString(10, record.auditChecksum());
                    ps.setBoolean(11, record.degradedFallbackUsed());
                    ps.setLong(12, record.latencyMs());
                    ps.setString(
                            13, serializeManifest(record.plugins(), record.topologicalOrder()));
                    ps.setTimestamp(14, Timestamp.from(record.createdAt()));
                    ps.setTimestamp(15, Timestamp.from(record.updatedAt()));
                    ps.executeUpdate();
                }

                try (PreparedStatement psAudit = conn.prepareStatement(insertAuditSql)) {
                    for (AirGappedAuditTransition tr : record.auditTrail()) {
                        bindAuditStatement(psAudit, tr);
                        psAudit.executeUpdate();
                    }
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to persist air-gapped policy", ex);
        }
    }

    private void updateInDatabase(
            AirGappedPolicyRecord updated,
            AirGappedAuditTransition newTransition,
            long expectedVersion) {
        ensureDdl();
        String updateSql =
                "UPDATE rj_stirling_pdf_core_f08_state_f08 "
                        + "SET state = ?, version = ?, abi_version = ?, policy_digest = ?, "
                        + "audit_checksum = ?, degraded_fallback_used = ?, latency_ms = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        String insertAuditSql =
                "INSERT INTO rj_stirling_pdf_core_f08_audit_f08 ("
                        + "id, policy_id, tenant_id, sequence_num, from_state, to_state, "
                        + "actor_id, event_type, reason, prev_checksum, checksum, occurred_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int affected;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, updated.state());
                    ps.setLong(2, updated.version());
                    ps.setString(3, updated.abiVersion());
                    ps.setString(4, updated.policyDigest());
                    ps.setString(5, updated.auditChecksum());
                    ps.setBoolean(6, updated.degradedFallbackUsed());
                    ps.setLong(7, updated.latencyMs());
                    ps.setTimestamp(8, Timestamp.from(updated.updatedAt()));
                    ps.setString(9, updated.id());
                    ps.setString(10, updated.tenantId());
                    ps.setLong(11, expectedVersion);
                    affected = ps.executeUpdate();
                }
                if (affected == 0) {
                    conn.rollback();
                    throw new PolicyConflictException(
                            CODE_VERSION_CONFLICT,
                            "Optimistic lock failed for policy " + updated.id());
                }

                try (PreparedStatement psAudit = conn.prepareStatement(insertAuditSql)) {
                    bindAuditStatement(psAudit, newTransition);
                    psAudit.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update air-gapped policy", ex);
        }
    }

    private void deleteFromDatabase(String tenantId, String policyId) {
        ensureDdl();
        String deleteAuditsSql =
                "DELETE FROM rj_stirling_pdf_core_f08_audit_f08 WHERE policy_id = ? AND tenant_id = ?";
        String deleteStateSql =
                "DELETE FROM rj_stirling_pdf_core_f08_state_f08 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement psAudit = conn.prepareStatement(deleteAuditsSql)) {
                    psAudit.setString(1, policyId);
                    psAudit.setString(2, tenantId);
                    psAudit.executeUpdate();
                }
                try (PreparedStatement psState = conn.prepareStatement(deleteStateSql)) {
                    psState.setString(1, policyId);
                    psState.setString(2, tenantId);
                    psState.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete air-gapped policy", ex);
        }
    }

    private Optional<AirGappedPolicyRecord> selectFromDatabaseById(
            String tenantId, String policyId) {
        ensureDdl();
        String sql =
                "SELECT id, tenant_id, idempotency_key, payload_sha256, state, version, "
                        + "realm_name, abi_version, policy_digest, audit_checksum, "
                        + "degraded_fallback_used, latency_ms, manifest_json, created_at, updated_at "
                        + "FROM rj_stirling_pdf_core_f08_state_f08 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, policyId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                PersistedManifestPayload manifest =
                        deserializeManifest(rs.getString("manifest_json"));
                List<AirGappedAuditTransition> audits = loadAudits(conn, tenantId, policyId);
                return Optional.of(
                        new AirGappedPolicyRecord(
                                rs.getString("id"),
                                rs.getString("tenant_id"),
                                rs.getString("idempotency_key"),
                                rs.getString("payload_sha256"),
                                rs.getString("state"),
                                rs.getLong("version"),
                                rs.getString("realm_name"),
                                rs.getString("abi_version"),
                                rs.getString("policy_digest"),
                                rs.getString("audit_checksum"),
                                rs.getBoolean("degraded_fallback_used"),
                                rs.getLong("latency_ms"),
                                manifest.plugins(),
                                manifest.topologicalOrder(),
                                audits,
                                toInstant(rs.getTimestamp("created_at")),
                                toInstant(rs.getTimestamp("updated_at"))));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load air-gapped policy", ex);
        }
    }

    private List<AirGappedAuditTransition> loadAudits(
            Connection conn, String tenantId, String policyId) throws SQLException {
        String sql =
                "SELECT id, policy_id, tenant_id, sequence_num, from_state, to_state, "
                        + "actor_id, event_type, reason, prev_checksum, checksum, occurred_at "
                        + "FROM rj_stirling_pdf_core_f08_audit_f08 "
                        + "WHERE policy_id = ? AND tenant_id = ? "
                        + "ORDER BY sequence_num ASC";
        List<AirGappedAuditTransition> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, policyId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(
                            new AirGappedAuditTransition(
                                    rs.getString("id"),
                                    rs.getString("policy_id"),
                                    rs.getString("tenant_id"),
                                    rs.getInt("sequence_num"),
                                    rs.getString("from_state"),
                                    rs.getString("to_state"),
                                    rs.getString("actor_id"),
                                    rs.getString("event_type"),
                                    rs.getString("reason"),
                                    rs.getString("prev_checksum"),
                                    rs.getString("checksum"),
                                    toInstant(rs.getTimestamp("occurred_at"))));
                }
            }
        }
        return list;
    }

    private static void bindAuditStatement(PreparedStatement ps, AirGappedAuditTransition tr)
            throws SQLException {
        ps.setString(1, tr.id());
        ps.setString(2, tr.policyId());
        ps.setString(3, tr.tenantId());
        ps.setInt(4, tr.sequenceNum());
        ps.setString(5, tr.fromState());
        ps.setString(6, tr.toState());
        ps.setString(7, tr.actorId());
        ps.setString(8, tr.eventType());
        ps.setString(9, tr.reason());
        ps.setString(10, tr.prevChecksum());
        ps.setString(11, tr.checksum());
        ps.setTimestamp(12, Timestamp.from(tr.occurredAt()));
    }

    private String serializeManifest(List<PluginManifest> plugins, List<String> topologicalOrder) {
        try {
            return objectMapper.writeValueAsString(
                    new PersistedManifestPayload(plugins, topologicalOrder));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize manifest payload", ex);
        }
    }

    private PersistedManifestPayload deserializeManifest(String json) {
        if (json == null || json.isBlank()) {
            return new PersistedManifestPayload(List.of(), List.of());
        }
        try {
            PersistedManifestPayload parsed =
                    objectMapper.readValue(json, PersistedManifestPayload.class);
            return parsed == null ? new PersistedManifestPayload(List.of(), List.of()) : parsed;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize manifest payload", ex);
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static String compositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }
}
