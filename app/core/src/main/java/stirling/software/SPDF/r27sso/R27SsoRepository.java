package stirling.software.SPDF.r27sso;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r27sso.R27SsoModels.CreateSsoOutcome;
import stirling.software.SPDF.r27sso.R27SsoModels.ImmutableAuditEntry;
import stirling.software.SPDF.r27sso.R27SsoModels.R27SsoException;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimUserRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.SsoConnectionRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for R43-F27 SSO/SCIM connections and append-only hash-chained audit log,
 * with a thread-safe in-memory fallback when no {@link DataSource} bean is present in unit tests.
 */
@Repository
public class R27SsoRepository {

    public static final String GENESIS_HASH = "0".repeat(64);

    @FunctionalInterface
    public interface AuditHashCalculator {
        String compute(
                String prevHash, String tenantId, String action, String actor, Instant timestamp);
    }

    private final ObjectMapper objectMapper;
    private final DataSource dataSource;

    private final ConcurrentHashMap<String, Object> tenantLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SsoConnectionRecord> memConnections =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> memIdempotencyIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<ImmutableAuditEntry>> memAuditByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<ScimUserRecord>> memScimUsersByKey =
            new ConcurrentHashMap<>();

    @Autowired
    public R27SsoRepository(
            ObjectMapper objectMapper, @Autowired(required = false) DataSource dataSource) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.dataSource = dataSource;
    }

    public R27SsoRepository(ObjectMapper objectMapper) {
        this(objectMapper, null);
    }

    public CreateSsoOutcome insertIdempotent(SsoConnectionRecord candidate) {
        Object lock = tenantLock(candidate.tenantId());
        synchronized (lock) {
            if (dataSource != null) {
                return insertIdempotentJdbc(candidate);
            }
            return insertIdempotentMemory(candidate);
        }
    }

    public Optional<SsoConnectionRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        SsoConnectionRecord rec = memConnections.get(id);
        if (rec != null && tenantId.equals(rec.tenantId())) {
            return Optional.of(rec);
        }
        return Optional.empty();
    }

    public List<SsoConnectionRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        List<SsoConnectionRecord> result = new ArrayList<>();
        for (SsoConnectionRecord rec : memConnections.values()) {
            if (tenantId.equals(rec.tenantId())) {
                result.add(rec);
            }
        }
        result.sort(Comparator.comparing(SsoConnectionRecord::createdAt).reversed());
        return result;
    }

    public SsoConnectionRecord updateOptimistic(
            String tenantId,
            String id,
            long expectedVersion,
            String issuerUrl,
            String clientId,
            boolean scimEnabled,
            Map<String, String> roleMapping,
            String status,
            String payloadSha256,
            Instant updatedAt) {
        Object lock = tenantLock(tenantId);
        synchronized (lock) {
            if (dataSource != null) {
                return updateOptimisticJdbc(
                        tenantId,
                        id,
                        expectedVersion,
                        issuerUrl,
                        clientId,
                        scimEnabled,
                        roleMapping,
                        status,
                        payloadSha256,
                        updatedAt);
            }
            return updateOptimisticMemory(
                    tenantId,
                    id,
                    expectedVersion,
                    issuerUrl,
                    clientId,
                    scimEnabled,
                    roleMapping,
                    status,
                    payloadSha256,
                    updatedAt);
        }
    }

    public boolean deleteById(String tenantId, String id) {
        Object lock = tenantLock(tenantId);
        synchronized (lock) {
            if (dataSource != null) {
                return deleteByIdJdbc(tenantId, id);
            }
            SsoConnectionRecord existing = memConnections.get(id);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                return false;
            }
            memConnections.remove(id);
            memIdempotencyIndex.remove(
                    idempotencyCompositeKey(tenantId, existing.idempotencyKey()));
            return true;
        }
    }

    /**
     * Append-only insertion into the hash-chained audit ledger. No update or delete operations are
     * permitted on audit entries.
     */
    public ImmutableAuditEntry appendAuditEntry(
            String tenantId,
            String connectionId,
            String action,
            String actor,
            String detailsJson,
            Instant createdAt,
            AuditHashCalculator hashCalculator) {
        Object lock = tenantLock(tenantId);
        synchronized (lock) {
            if (dataSource != null) {
                return appendAuditJdbc(
                        tenantId,
                        connectionId,
                        action,
                        actor,
                        detailsJson,
                        createdAt,
                        hashCalculator);
            }
            return appendAuditMemory(
                    tenantId, connectionId, action, actor, detailsJson, createdAt, hashCalculator);
        }
    }

    public List<ImmutableAuditEntry> listAuditEntries(String tenantId) {
        if (dataSource != null) {
            return listAuditJdbc(tenantId);
        }
        Object lock = tenantLock(tenantId);
        synchronized (lock) {
            List<ImmutableAuditEntry> entries = memAuditByTenant.get(tenantId);
            return entries == null ? List.of() : List.copyOf(entries);
        }
    }

    public ScimUserRecord saveScimUser(ScimUserRecord user) {
        String key = user.tenantId() + "::" + user.connectionId();
        Object lock = tenantLock(user.tenantId());
        synchronized (lock) {
            memScimUsersByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(user);
            return user;
        }
    }

    public List<ScimUserRecord> listScimUsers(String tenantId, String connectionId) {
        String key = tenantId + "::" + connectionId;
        Object lock = tenantLock(tenantId);
        synchronized (lock) {
            List<ScimUserRecord> list = memScimUsersByKey.get(key);
            return list == null ? List.of() : List.copyOf(list);
        }
    }

    // ---- In-memory implementation ----

    private CreateSsoOutcome insertIdempotentMemory(SsoConnectionRecord candidate) {
        String compKey = idempotencyCompositeKey(candidate.tenantId(), candidate.idempotencyKey());
        String existingId = memIdempotencyIndex.get(compKey);
        if (existingId != null) {
            SsoConnectionRecord existing = memConnections.get(existingId);
            if (existing != null) {
                if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                    return new CreateSsoOutcome(existing, true);
                }
                throw new R27SsoException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key was already used with a different request payload",
                        false);
            }
        }
        memConnections.put(candidate.id(), candidate);
        memIdempotencyIndex.put(compKey, candidate.id());
        return new CreateSsoOutcome(candidate, false);
    }

    private SsoConnectionRecord updateOptimisticMemory(
            String tenantId,
            String id,
            long expectedVersion,
            String issuerUrl,
            String clientId,
            boolean scimEnabled,
            Map<String, String> roleMapping,
            String status,
            String payloadSha256,
            Instant updatedAt) {
        SsoConnectionRecord existing = memConnections.get(id);
        if (existing == null || !tenantId.equals(existing.tenantId())) {
            throw new R27SsoException(404, "NOT_FOUND", "SSO connection not found", false);
        }
        if (existing.version() != expectedVersion) {
            throw new R27SsoException(
                    409,
                    "VERSION_CONFLICT",
                    "Optimistic locking version mismatch: expected "
                            + expectedVersion
                            + " but current is "
                            + existing.version(),
                    true);
        }
        SsoConnectionRecord updated =
                new SsoConnectionRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.providerType(),
                        issuerUrl,
                        clientId,
                        scimEnabled,
                        roleMapping,
                        status,
                        payloadSha256,
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        updatedAt);
        memConnections.put(id, updated);
        return updated;
    }

    private ImmutableAuditEntry appendAuditMemory(
            String tenantId,
            String connectionId,
            String action,
            String actor,
            String detailsJson,
            Instant createdAt,
            AuditHashCalculator hashCalculator) {
        List<ImmutableAuditEntry> list =
                memAuditByTenant.computeIfAbsent(tenantId, k -> new ArrayList<>());
        String prevHash = list.isEmpty() ? GENESIS_HASH : list.get(list.size() - 1).entryHash();
        long nextSeq = list.size() + 1L;
        String entryHash = hashCalculator.compute(prevHash, tenantId, action, actor, createdAt);
        ImmutableAuditEntry entry =
                new ImmutableAuditEntry(
                        "aud_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        nextSeq,
                        connectionId,
                        action,
                        actor,
                        detailsJson,
                        prevHash,
                        entryHash,
                        createdAt);
        list.add(entry);
        return entry;
    }

    // ---- JDBC implementation ----

    private CreateSsoOutcome insertIdempotentJdbc(SsoConnectionRecord candidate) {
        Optional<SsoConnectionRecord> existingOpt =
                findByIdempotencyKeyJdbc(candidate.tenantId(), candidate.idempotencyKey());
        if (existingOpt.isPresent()) {
            SsoConnectionRecord existing = existingOpt.get();
            if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                return new CreateSsoOutcome(existing, true);
            }
            throw new R27SsoException(
                    409,
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key was already used with a different request payload",
                    false);
        }

        String sql =
                "INSERT INTO rj_stirling_pdf_sso_scim_connections_f27 "
                        + "(id, tenant_id, idempotency_key, provider_type, issuer_url, client_id, "
                        + "scim_enabled, role_mapping_json, status, payload_sha256, version, "
                        + "created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, candidate.id());
            ps.setString(2, candidate.tenantId());
            ps.setString(3, candidate.idempotencyKey());
            ps.setString(4, candidate.providerType());
            ps.setString(5, candidate.issuerUrl());
            ps.setString(6, candidate.clientId());
            ps.setBoolean(7, candidate.scimEnabled());
            ps.setString(8, serializeMap(candidate.roleMapping()));
            ps.setString(9, candidate.status());
            ps.setString(10, candidate.payloadSha256());
            ps.setLong(11, candidate.version());
            ps.setString(12, candidate.createdBy());
            ps.setTimestamp(13, Timestamp.from(candidate.createdAt()));
            ps.setTimestamp(14, Timestamp.from(candidate.updatedAt()));
            ps.executeUpdate();
            return new CreateSsoOutcome(candidate, false);
        } catch (SQLException ex) {
            Optional<SsoConnectionRecord> raceExisting =
                    findByIdempotencyKeyJdbc(candidate.tenantId(), candidate.idempotencyKey());
            if (raceExisting.isPresent()) {
                if (raceExisting.get().payloadSha256().equals(candidate.payloadSha256())) {
                    return new CreateSsoOutcome(raceExisting.get(), true);
                }
                throw new R27SsoException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key was already used with a different request payload",
                        false);
            }
            throw new IllegalStateException("Failed to insert SSO connection", ex);
        }
    }

    private Optional<SsoConnectionRecord> findByIdempotencyKeyJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, provider_type, issuer_url, client_id, "
                        + "scim_enabled, role_mapping_json, status, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_sso_scim_connections_f27 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapConnectionRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to query SSO connection by idempotency key", ex);
        }
    }

    private Optional<SsoConnectionRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, provider_type, issuer_url, client_id, "
                        + "scim_enabled, role_mapping_json, status, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_sso_scim_connections_f27 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapConnectionRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query SSO connection by id", ex);
        }
    }

    private List<SsoConnectionRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, provider_type, issuer_url, client_id, "
                        + "scim_enabled, role_mapping_json, status, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_sso_scim_connections_f27 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<SsoConnectionRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapConnectionRow(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list SSO connections", ex);
        }
    }

    private SsoConnectionRecord updateOptimisticJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            String issuerUrl,
            String clientId,
            boolean scimEnabled,
            Map<String, String> roleMapping,
            String status,
            String payloadSha256,
            Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_sso_scim_connections_f27 "
                        + "SET issuer_url = ?, client_id = ?, scim_enabled = ?, role_mapping_json = ?, "
                        + "status = ?, payload_sha256 = ?, version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, issuerUrl);
            ps.setString(2, clientId);
            ps.setBoolean(3, scimEnabled);
            ps.setString(4, serializeMap(roleMapping));
            ps.setString(5, status);
            ps.setString(6, payloadSha256);
            ps.setTimestamp(7, Timestamp.from(updatedAt));
            ps.setString(8, id);
            ps.setString(9, tenantId);
            ps.setLong(10, expectedVersion);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                Optional<SsoConnectionRecord> current = findByIdJdbc(tenantId, id);
                if (current.isEmpty()) {
                    throw new R27SsoException(404, "NOT_FOUND", "SSO connection not found", false);
                }
                throw new R27SsoException(
                        409,
                        "VERSION_CONFLICT",
                        "Optimistic locking version mismatch: expected "
                                + expectedVersion
                                + " but current is "
                                + current.get().version(),
                        true);
            }
            return findByIdJdbc(tenantId, id)
                    .orElseThrow(
                            () ->
                                    new IllegalStateException(
                                            "Updated SSO connection disappeared unexpectedly"));
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update SSO connection", ex);
        }
    }

    private boolean deleteByIdJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_sso_scim_connections_f27 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete SSO connection", ex);
        }
    }

    private ImmutableAuditEntry appendAuditJdbc(
            String tenantId,
            String connectionId,
            String action,
            String actor,
            String detailsJson,
            Instant createdAt,
            AuditHashCalculator hashCalculator) {
        String latestSql =
                "SELECT sequence_num, entry_hash FROM rj_stirling_pdf_sso_audit_log_f27 "
                        + "WHERE tenant_id = ? ORDER BY sequence_num DESC LIMIT 1";
        String insertSql =
                "INSERT INTO rj_stirling_pdf_sso_audit_log_f27 "
                        + "(id, tenant_id, sequence_num, connection_id, action, actor, "
                        + "details_json, prev_hash, entry_hash, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            long lastSeq = 0L;
            String prevHash = GENESIS_HASH;
            try (PreparedStatement ps = conn.prepareStatement(latestSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        lastSeq = rs.getLong("sequence_num");
                        prevHash = rs.getString("entry_hash");
                    }
                }
            }
            long nextSeq = lastSeq + 1L;
            String entryId = "aud_" + UUID.randomUUID().toString().replace("-", "");
            String entryHash = hashCalculator.compute(prevHash, tenantId, action, actor, createdAt);
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, entryId);
                ps.setString(2, tenantId);
                ps.setLong(3, nextSeq);
                ps.setString(4, connectionId);
                ps.setString(5, action);
                ps.setString(6, actor);
                ps.setString(7, detailsJson);
                ps.setString(8, prevHash);
                ps.setString(9, entryHash);
                ps.setTimestamp(10, Timestamp.from(createdAt));
                ps.executeUpdate();
            }
            return new ImmutableAuditEntry(
                    entryId,
                    tenantId,
                    nextSeq,
                    connectionId,
                    action,
                    actor,
                    detailsJson,
                    prevHash,
                    entryHash,
                    createdAt);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append immutable audit entry", ex);
        }
    }

    private List<ImmutableAuditEntry> listAuditJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, sequence_num, connection_id, action, actor, "
                        + "details_json, prev_hash, entry_hash, created_at "
                        + "FROM rj_stirling_pdf_sso_audit_log_f27 "
                        + "WHERE tenant_id = ? ORDER BY sequence_num ASC";
        List<ImmutableAuditEntry> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(
                            new ImmutableAuditEntry(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getLong("sequence_num"),
                                    rs.getString("connection_id"),
                                    rs.getString("action"),
                                    rs.getString("actor"),
                                    rs.getString("details_json"),
                                    rs.getString("prev_hash"),
                                    rs.getString("entry_hash"),
                                    rs.getTimestamp("created_at").toInstant()));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list immutable audit entries", ex);
        }
    }

    private SsoConnectionRecord mapConnectionRow(ResultSet rs) throws SQLException {
        return new SsoConnectionRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("provider_type"),
                rs.getString("issuer_url"),
                rs.getString("client_id"),
                rs.getBoolean("scim_enabled"),
                deserializeMap(rs.getString("role_mapping_json")),
                rs.getString("status"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private String serializeMap(Map<String, String> map) {
        try {
            return objectMapper.writeValueAsString(map == null ? Map.of() : map);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize role mapping JSON", ex);
        }
    }

    private Map<String, String> deserializeMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<?, ?> raw = objectMapper.readValue(json, Map.class);
            Map<String, String> result = new LinkedHashMap<>();
            if (raw != null) {
                for (Map.Entry<?, ?> entry : raw.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        result.put(
                                String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                }
            }
            return result;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize role mapping JSON", ex);
        }
    }

    private Object tenantLock(String tenantId) {
        return tenantLocks.computeIfAbsent(tenantId, k -> new Object());
    }

    private static String idempotencyCompositeKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }
}
