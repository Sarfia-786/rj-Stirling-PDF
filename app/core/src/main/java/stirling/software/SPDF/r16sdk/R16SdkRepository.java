package stirling.software.SPDF.r16sdk;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r16sdk.R16SdkModels.GrantAuditEventRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.SdkApiKeyGrantRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC DataSource-backed repository for R43-F16 API key grants, audit events, and immutable usage
 * ledger with tenant-scoped idempotency uniqueness and optimistic locking.
 */
@Repository
public class R16SdkRepository {

    public record UpsertResult(SdkApiKeyGrantRecord record, boolean created) {}

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final Map<String, SdkApiKeyGrantRecord> grantsById = new ConcurrentHashMap<>();
    private final Map<String, String> idByTenantIdempotency = new ConcurrentHashMap<>();
    private final Map<String, String> idByKeyHash = new ConcurrentHashMap<>();
    private final Map<String, List<GrantAuditEventRecord>> eventsByGrantId =
            new ConcurrentHashMap<>();
    private final List<UsageLedgerRecord> usageLedger = new CopyOnWriteArrayList<>();

    @Autowired
    public R16SdkRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public synchronized UpsertResult insertIdempotent(
            SdkApiKeyGrantRecord candidate, GrantAuditEventRecord initialEvent) {
        if (dataSource != null) {
            return insertIdempotentJdbc(candidate, initialEvent);
        }
        String compositeKey = candidate.tenantId() + "::" + candidate.idempotencyKey();
        String existingId = idByTenantIdempotency.get(compositeKey);
        if (existingId != null) {
            SdkApiKeyGrantRecord existing = grantsById.get(existingId);
            if (existing != null) {
                if (!existing.payloadSha256().equals(candidate.payloadSha256())) {
                    throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                }
                return new UpsertResult(existing, false);
            }
        }
        grantsById.put(candidate.id(), candidate);
        idByTenantIdempotency.put(compositeKey, candidate.id());
        idByKeyHash.put(candidate.grantKeyHashSha256(), candidate.id());
        eventsByGrantId
                .computeIfAbsent(candidate.id(), k -> new CopyOnWriteArrayList<>())
                .add(initialEvent);
        return new UpsertResult(candidate, true);
    }

    public Optional<SdkApiKeyGrantRecord> findByIdAndTenant(String id, String tenantId) {
        if (dataSource != null) {
            return findByIdAndTenantJdbc(id, tenantId);
        }
        SdkApiKeyGrantRecord rec = grantsById.get(id);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    public Optional<SdkApiKeyGrantRecord> findByKeyHashAndTenant(String keyHash, String tenantId) {
        if (dataSource != null) {
            return findByKeyHashAndTenantJdbc(keyHash, tenantId);
        }
        String id = idByKeyHash.get(keyHash);
        if (id == null) {
            return Optional.empty();
        }
        return findByIdAndTenant(id, tenantId);
    }

    public List<SdkApiKeyGrantRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return grantsById.values().stream()
                .filter(g -> g.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(SdkApiKeyGrantRecord::createdAt).reversed())
                .toList();
    }

    public synchronized Optional<SdkApiKeyGrantRecord> updateOptimistic(
            SdkApiKeyGrantRecord updated, long expectedVersion, GrantAuditEventRecord auditEvent) {
        if (dataSource != null) {
            return updateOptimisticJdbc(updated, expectedVersion, auditEvent);
        }
        SdkApiKeyGrantRecord current = grantsById.get(updated.id());
        if (current == null || !current.tenantId().equals(updated.tenantId())) {
            return Optional.empty();
        }
        if (current.version() != expectedVersion) {
            throw new IllegalStateException("VERSION_CONFLICT");
        }
        grantsById.put(updated.id(), updated);
        eventsByGrantId
                .computeIfAbsent(updated.id(), k -> new CopyOnWriteArrayList<>())
                .add(auditEvent);
        return Optional.of(updated);
    }

    public synchronized boolean deleteCascade(String id, String tenantId) {
        if (dataSource != null) {
            return deleteCascadeJdbc(id, tenantId);
        }
        SdkApiKeyGrantRecord existing = grantsById.get(id);
        if (existing == null || !existing.tenantId().equals(tenantId)) {
            return false;
        }
        grantsById.remove(id);
        idByTenantIdempotency.remove(tenantId + "::" + existing.idempotencyKey());
        idByKeyHash.remove(existing.grantKeyHashSha256());
        eventsByGrantId.remove(id);
        return true;
    }

    public List<GrantAuditEventRecord> listEvents(String grantId, String tenantId) {
        if (dataSource != null) {
            return listEventsJdbc(grantId, tenantId);
        }
        return eventsByGrantId.getOrDefault(grantId, List.of()).stream()
                .filter(e -> e.tenantId().equals(tenantId))
                .toList();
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
            return listUsageByTenantJdbc(tenantId);
        }
        return usageLedger.stream().filter(u -> u.tenantId().equals(tenantId)).toList();
    }

    private UpsertResult insertIdempotentJdbc(SdkApiKeyGrantRecord c, GrantAuditEventRecord event) {
        String lookupSql =
                "SELECT * FROM rj_stirling_pdf_api_key_grants_f16 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(lookupSql)) {
            ps.setString(1, c.tenantId());
            ps.setString(2, c.idempotencyKey());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    SdkApiKeyGrantRecord existing = mapGrant(rs);
                    if (!existing.payloadSha256().equals(c.payloadSha256())) {
                        throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                    }
                    return new UpsertResult(existing, false);
                }
            }
            String insertSql =
                    "INSERT INTO rj_stirling_pdf_api_key_grants_f16 "
                            + "(id, tenant_id, idempotency_key, client_name, sdk_language, "
                            + "api_version, contract_sha256, grant_key_hash_sha256, scopes_json, "
                            + "status, revoke_reason, expires_at, payload_sha256, version, "
                            + "created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                ins.setString(1, c.id());
                ins.setString(2, c.tenantId());
                ins.setString(3, c.idempotencyKey());
                ins.setString(4, c.clientName());
                ins.setString(5, c.sdkLanguage());
                ins.setString(6, c.apiVersion());
                ins.setString(7, c.contractSha256());
                ins.setString(8, c.grantKeyHashSha256());
                ins.setString(9, objectMapper.writeValueAsString(c.scopes()));
                ins.setString(10, c.status());
                ins.setString(11, c.revokeReason());
                ins.setTimestamp(12, Timestamp.from(c.expiresAt()));
                ins.setString(13, c.payloadSha256());
                ins.setLong(14, c.version());
                ins.setString(15, c.createdBy());
                ins.setTimestamp(16, Timestamp.from(c.createdAt()));
                ins.setTimestamp(17, Timestamp.from(c.updatedAt()));
                ins.executeUpdate();
            }
            insertEventJdbc(conn, event);
            return new UpsertResult(c, true);
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error inserting R43-F16 grant", ex);
        }
    }

    private void insertEventJdbc(Connection conn, GrantAuditEventRecord e) throws SQLException {
        String sql =
                "INSERT INTO rj_stirling_pdf_api_key_grant_events_f16 "
                        + "(event_id, grant_id, tenant_id, action, actor_id, detail, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, e.eventId());
            ps.setString(2, e.grantId());
            ps.setString(3, e.tenantId());
            ps.setString(4, e.action());
            ps.setString(5, e.actorId());
            ps.setString(6, e.detail());
            ps.setTimestamp(7, Timestamp.from(e.recordedAt()));
            ps.executeUpdate();
        }
    }

    private Optional<SdkApiKeyGrantRecord> findByIdAndTenantJdbc(String id, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_api_key_grants_f16 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapGrant(rs)) : Optional.empty();
            }
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error finding R43-F16 grant", ex);
        }
    }

    private Optional<SdkApiKeyGrantRecord> findByKeyHashAndTenantJdbc(
            String keyHash, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_api_key_grants_f16 "
                        + "WHERE grant_key_hash_sha256 = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, keyHash);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapGrant(rs)) : Optional.empty();
            }
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error finding R43-F16 grant by hash", ex);
        }
    }

    private List<SdkApiKeyGrantRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_api_key_grants_f16 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<SdkApiKeyGrantRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapGrant(rs));
                }
            }
            return out;
        } catch (SQLException | JacksonException ex) {
            throw new IllegalStateException("JDBC error listing R43-F16 grants", ex);
        }
    }

    private Optional<SdkApiKeyGrantRecord> updateOptimisticJdbc(
            SdkApiKeyGrantRecord u, long expectedVersion, GrantAuditEventRecord event) {
        if (findByIdAndTenantJdbc(u.id(), u.tenantId()).isEmpty()) {
            return Optional.empty();
        }
        String sql =
                "UPDATE rj_stirling_pdf_api_key_grants_f16 SET "
                        + "status = ?, revoke_reason = ?, version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, u.status());
            ps.setString(2, u.revokeReason());
            ps.setLong(3, u.version());
            ps.setTimestamp(4, Timestamp.from(u.updatedAt()));
            ps.setString(5, u.id());
            ps.setString(6, u.tenantId());
            ps.setLong(7, expectedVersion);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("VERSION_CONFLICT");
            }
            insertEventJdbc(conn, event);
            return Optional.of(u);
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error updating R43-F16 grant", ex);
        }
    }

    private boolean deleteCascadeJdbc(String id, String tenantId) {
        String sql =
                "DELETE FROM rj_stirling_pdf_api_key_grants_f16 WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error deleting R43-F16 grant", ex);
        }
    }

    private List<GrantAuditEventRecord> listEventsJdbc(String grantId, String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_api_key_grant_events_f16 "
                        + "WHERE grant_id = ? AND tenant_id = ? ORDER BY recorded_at ASC";
        List<GrantAuditEventRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, grantId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new GrantAuditEventRecord(
                                    rs.getString("event_id"),
                                    rs.getString("grant_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("action"),
                                    rs.getString("actor_id"),
                                    rs.getString("detail"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F16 events", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_sdk_usage_f16 "
                        + "(usage_id, tenant_id, principal_id, operation, resource_id, "
                        + "server_latency_ms, status_code, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.usageId());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.principalId());
            ps.setString(4, entry.operation());
            ps.setString(5, entry.resourceId());
            ps.setLong(6, entry.serverLatencyMs());
            ps.setInt(7, entry.statusCode());
            ps.setTimestamp(8, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error appending R43-F16 usage", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageByTenantJdbc(String tenantId) {
        String sql =
                "SELECT * FROM rj_stirling_pdf_sdk_usage_f16 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at ASC";
        List<UsageLedgerRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new UsageLedgerRecord(
                                    rs.getString("usage_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("principal_id"),
                                    rs.getString("operation"),
                                    rs.getString("resource_id"),
                                    rs.getLong("server_latency_ms"),
                                    rs.getInt("status_code"),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return out;
        } catch (SQLException ex) {
            throw new IllegalStateException("JDBC error listing R43-F16 usage", ex);
        }
    }

    private SdkApiKeyGrantRecord mapGrant(ResultSet rs) throws SQLException, JacksonException {
        List<String> scopes = new ArrayList<>();
        JsonNode node = objectMapper.readTree(rs.getString("scopes_json"));
        if (node.isArray()) {
            for (JsonNode n : node) {
                scopes.add(n.asString());
            }
        }
        return new SdkApiKeyGrantRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("client_name"),
                rs.getString("sdk_language"),
                rs.getString("api_version"),
                rs.getString("contract_sha256"),
                rs.getString("grant_key_hash_sha256"),
                List.copyOf(scopes),
                rs.getString("status"),
                rs.getString("revoke_reason"),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
