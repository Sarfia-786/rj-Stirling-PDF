package stirling.software.SPDF.r20billing;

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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r20billing.R20BillingModels.BillingEntitlementRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.CreateEntitlementOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.MeterEventRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.UsageLedgerRecord;

/**
 * JDBC-backed repository for R43-F20 billing entitlements, cascading meter events, and immutable
 * usage ledger, with a thread-safe in-memory fallback when no {@link DataSource} is configured.
 */
@Repository
public class R20BillingRepository {

    public static class IdempotencyConflictException extends IllegalStateException {
        public IdempotencyConflictException(String message) {
            super(message);
        }
    }

    public static class VersionConflictException extends IllegalStateException {
        public VersionConflictException(String message) {
            super(message);
        }
    }

    private final DataSource dataSource;
    private final Object inMemoryLock = new Object();
    private final ConcurrentHashMap<String, BillingEntitlementRecord> entitlementsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByTenantAndIdempotencyKey =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<MeterEventRecord>> meterEventsByEntitlement =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> immutableUsageLedger =
            new CopyOnWriteArrayList<>();

    @Autowired
    public R20BillingRepository(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public R20BillingRepository() {
        this(null);
    }

    public CreateEntitlementOutcome createEntitlement(BillingEntitlementRecord candidate) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        if (dataSource != null) {
            return createEntitlementJdbc(candidate);
        }
        synchronized (inMemoryLock) {
            String compositeKey = tenantIdemKey(candidate.tenantId(), candidate.idempotencyKey());
            String existingId = idByTenantAndIdempotencyKey.get(compositeKey);
            if (existingId != null) {
                BillingEntitlementRecord existing = entitlementsById.get(existingId);
                if (existing != null) {
                    if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                        return new CreateEntitlementOutcome(existing, true);
                    }
                    throw new IdempotencyConflictException(
                            "IDEMPOTENCY_CONFLICT: idempotency key already bound to a different payload");
                }
            }
            entitlementsById.put(candidate.id(), candidate);
            idByTenantAndIdempotencyKey.put(compositeKey, candidate.id());
            meterEventsByEntitlement.putIfAbsent(candidate.id(), new CopyOnWriteArrayList<>());
            return new CreateEntitlementOutcome(candidate, false);
        }
    }

    public List<BillingEntitlementRecord> listEntitlements(String tenantId) {
        if (dataSource != null) {
            return listEntitlementsJdbc(tenantId);
        }
        return entitlementsById.values().stream()
                .filter(e -> tenantId.equals(e.tenantId()))
                .sorted(Comparator.comparing(BillingEntitlementRecord::createdAt))
                .toList();
    }

    public Optional<BillingEntitlementRecord> findEntitlement(String tenantId, String id) {
        if (dataSource != null) {
            return findEntitlementJdbc(tenantId, id);
        }
        BillingEntitlementRecord found = entitlementsById.get(id);
        if (found == null || !tenantId.equals(found.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(found);
    }

    public BillingEntitlementRecord updateEntitlementAndInsertMeterEvent(
            BillingEntitlementRecord updated, long expectedVersion, MeterEventRecord meterEvent) {
        Objects.requireNonNull(updated, "updated must not be null");
        Objects.requireNonNull(meterEvent, "meterEvent must not be null");
        if (dataSource != null) {
            return updateEntitlementAndInsertMeterEventJdbc(updated, expectedVersion, meterEvent);
        }
        synchronized (inMemoryLock) {
            BillingEntitlementRecord current = entitlementsById.get(updated.id());
            if (current == null || !updated.tenantId().equals(current.tenantId())) {
                throw new IllegalStateException("ENTITLEMENT_NOT_FOUND");
            }
            if (current.version() != expectedVersion) {
                throw new VersionConflictException(
                        "VERSION_CONFLICT: expected version "
                                + expectedVersion
                                + " but current version is "
                                + current.version());
            }
            entitlementsById.put(updated.id(), updated);
            meterEventsByEntitlement
                    .computeIfAbsent(updated.id(), k -> new CopyOnWriteArrayList<>())
                    .add(meterEvent);
            return updated;
        }
    }

    public List<MeterEventRecord> listMeterEvents(String tenantId, String entitlementId) {
        if (dataSource != null) {
            return listMeterEventsJdbc(tenantId, entitlementId);
        }
        List<MeterEventRecord> events = meterEventsByEntitlement.get(entitlementId);
        if (events == null) {
            return List.of();
        }
        return events.stream()
                .filter(e -> tenantId.equals(e.tenantId()))
                .sorted(Comparator.comparing(MeterEventRecord::recordedAt))
                .toList();
    }

    public Map<String, Long> aggregateMeterEventsByWindow(String tenantId, String entitlementId) {
        List<MeterEventRecord> events = listMeterEvents(tenantId, entitlementId);
        Map<String, Long> totals = new LinkedHashMap<>();
        for (MeterEventRecord event : events) {
            totals.merge(event.windowBucket(), event.unitsDelta(), Long::sum);
        }
        return totals;
    }

    public boolean deleteEntitlement(String tenantId, String id) {
        if (dataSource != null) {
            return deleteEntitlementJdbc(tenantId, id);
        }
        synchronized (inMemoryLock) {
            BillingEntitlementRecord current = entitlementsById.get(id);
            if (current == null || !tenantId.equals(current.tenantId())) {
                return false;
            }
            entitlementsById.remove(id);
            idByTenantAndIdempotencyKey.remove(
                    tenantIdemKey(current.tenantId(), current.idempotencyKey()));
            meterEventsByEntitlement.remove(id);
            return true;
        }
    }

    public void appendUsageLedger(UsageLedgerRecord entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        if (dataSource != null) {
            appendUsageLedgerJdbc(entry);
            return;
        }
        immutableUsageLedger.add(entry);
    }

    public List<UsageLedgerRecord> listUsageLedger(String tenantId) {
        if (dataSource != null) {
            return listUsageLedgerJdbc(tenantId);
        }
        return immutableUsageLedger.stream()
                .filter(u -> tenantId.equals(u.tenantId()))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt))
                .toList();
    }

    private CreateEntitlementOutcome createEntitlementJdbc(BillingEntitlementRecord candidate) {
        Optional<BillingEntitlementRecord> existingOpt =
                findByTenantAndIdempotencyKeyJdbc(candidate.tenantId(), candidate.idempotencyKey());
        if (existingOpt.isPresent()) {
            return resolveIdempotencyCollision(existingOpt.get(), candidate);
        }

        String sql =
                "INSERT INTO rj_stirling_pdf_billing_entitlements_f20 "
                        + "(id, tenant_id, idempotency_key, plan_tier, billing_period, "
                        + "monthly_quota_units, consumed_units, overage_units, hard_cap_enabled, "
                        + "entitlement_status, stripe_customer_ref, payload_sha256, version, "
                        + "created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, candidate.id());
            ps.setString(2, candidate.tenantId());
            ps.setString(3, candidate.idempotencyKey());
            ps.setString(4, candidate.planTier());
            ps.setString(5, candidate.billingPeriod());
            ps.setLong(6, candidate.monthlyQuotaUnits());
            ps.setLong(7, candidate.consumedUnits());
            ps.setLong(8, candidate.overageUnits());
            ps.setBoolean(9, candidate.hardCapEnabled());
            ps.setString(10, candidate.entitlementStatus());
            ps.setString(11, candidate.stripeCustomerRef());
            ps.setString(12, candidate.payloadSha256());
            ps.setLong(13, candidate.version());
            ps.setString(14, candidate.createdBy());
            ps.setTimestamp(15, Timestamp.from(candidate.createdAt()));
            ps.setTimestamp(16, Timestamp.from(candidate.updatedAt()));
            ps.executeUpdate();
            return new CreateEntitlementOutcome(candidate, false);
        } catch (SQLException ex) {
            Optional<BillingEntitlementRecord> raceExisting =
                    findByTenantAndIdempotencyKeyJdbc(
                            candidate.tenantId(), candidate.idempotencyKey());
            if (raceExisting.isPresent()) {
                return resolveIdempotencyCollision(raceExisting.get(), candidate);
            }
            throw new IllegalStateException("Failed to insert billing entitlement", ex);
        }
    }

    private CreateEntitlementOutcome resolveIdempotencyCollision(
            BillingEntitlementRecord existing, BillingEntitlementRecord candidate) {
        if (existing.payloadSha256().equals(candidate.payloadSha256())) {
            return new CreateEntitlementOutcome(existing, true);
        }
        throw new IdempotencyConflictException(
                "IDEMPOTENCY_CONFLICT: idempotency key already bound to a different payload");
    }

    private Optional<BillingEntitlementRecord> findByTenantAndIdempotencyKeyJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, plan_tier, billing_period, "
                        + "monthly_quota_units, consumed_units, overage_units, hard_cap_enabled, "
                        + "entitlement_status, stripe_customer_ref, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_billing_entitlements_f20 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapEntitlement(rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query entitlement by idempotency key", ex);
        }
    }

    private List<BillingEntitlementRecord> listEntitlementsJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, plan_tier, billing_period, "
                        + "monthly_quota_units, consumed_units, overage_units, hard_cap_enabled, "
                        + "entitlement_status, stripe_customer_ref, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_billing_entitlements_f20 "
                        + "WHERE tenant_id = ? ORDER BY created_at ASC";
        List<BillingEntitlementRecord> results = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapEntitlement(rs));
                }
            }
            return results;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list billing entitlements", ex);
        }
    }

    private Optional<BillingEntitlementRecord> findEntitlementJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, plan_tier, billing_period, "
                        + "monthly_quota_units, consumed_units, overage_units, hard_cap_enabled, "
                        + "entitlement_status, stripe_customer_ref, payload_sha256, version, "
                        + "created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_billing_entitlements_f20 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapEntitlement(rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find billing entitlement", ex);
        }
    }

    private BillingEntitlementRecord updateEntitlementAndInsertMeterEventJdbc(
            BillingEntitlementRecord updated, long expectedVersion, MeterEventRecord meterEvent) {
        String updateSql =
                "UPDATE rj_stirling_pdf_billing_entitlements_f20 "
                        + "SET consumed_units = ?, overage_units = ?, entitlement_status = ?, "
                        + "version = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        String insertMeterSql =
                "INSERT INTO rj_stirling_pdf_billing_meter_events_f20 "
                        + "(id, entitlement_id, tenant_id, metric_name, window_bucket, "
                        + "units_delta, overage_delta, recorded_by, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setLong(1, updated.consumedUnits());
                    ps.setLong(2, updated.overageUnits());
                    ps.setString(3, updated.entitlementStatus());
                    ps.setLong(4, updated.version());
                    ps.setTimestamp(5, Timestamp.from(updated.updatedAt()));
                    ps.setString(6, updated.id());
                    ps.setString(7, updated.tenantId());
                    ps.setLong(8, expectedVersion);
                    int updatedRows = ps.executeUpdate();
                    if (updatedRows == 0) {
                        conn.rollback();
                        throw new VersionConflictException(
                                "VERSION_CONFLICT: expected version " + expectedVersion);
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(insertMeterSql)) {
                    ps.setString(1, meterEvent.id());
                    ps.setString(2, meterEvent.entitlementId());
                    ps.setString(3, meterEvent.tenantId());
                    ps.setString(4, meterEvent.metricName());
                    ps.setString(5, meterEvent.windowBucket());
                    ps.setLong(6, meterEvent.unitsDelta());
                    ps.setLong(7, meterEvent.overageDelta());
                    ps.setString(8, meterEvent.recordedBy());
                    ps.setTimestamp(9, Timestamp.from(meterEvent.recordedAt()));
                    ps.executeUpdate();
                }
                conn.commit();
                return updated;
            } catch (RuntimeException | SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                if (ex instanceof RuntimeException runtimeEx) {
                    throw runtimeEx;
                }
                throw new IllegalStateException("Failed to record meter event", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error recording meter event", ex);
        }
    }

    private List<MeterEventRecord> listMeterEventsJdbc(String tenantId, String entitlementId) {
        String sql =
                "SELECT id, entitlement_id, tenant_id, metric_name, window_bucket, "
                        + "units_delta, overage_delta, recorded_by, recorded_at "
                        + "FROM rj_stirling_pdf_billing_meter_events_f20 "
                        + "WHERE tenant_id = ? AND entitlement_id = ? ORDER BY recorded_at ASC";
        List<MeterEventRecord> events = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, entitlementId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(
                            new MeterEventRecord(
                                    rs.getString("id"),
                                    rs.getString("entitlement_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("metric_name"),
                                    rs.getString("window_bucket"),
                                    rs.getLong("units_delta"),
                                    rs.getLong("overage_delta"),
                                    rs.getString("recorded_by"),
                                    toInstant(rs.getTimestamp("recorded_at"))));
                }
            }
            return events;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list meter events", ex);
        }
    }

    private boolean deleteEntitlementJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_billing_entitlements_f20 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete billing entitlement", ex);
        }
    }

    private void appendUsageLedgerJdbc(UsageLedgerRecord entry) {
        String sql =
                "INSERT INTO rj_stirling_pdf_billing_usage_f20 "
                        + "(id, tenant_id, entitlement_id, event_type, cloud_event_type, "
                        + "actor_id, units_delta, payload_json, correlation_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, entry.id());
            ps.setString(2, entry.tenantId());
            ps.setString(3, entry.entitlementId());
            ps.setString(4, entry.eventType());
            ps.setString(5, entry.cloudEventType());
            ps.setString(6, entry.actorId());
            ps.setLong(7, entry.unitsDelta());
            ps.setString(8, entry.payloadJson());
            ps.setString(9, entry.correlationId());
            ps.setTimestamp(10, Timestamp.from(entry.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append billing usage ledger entry", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageLedgerJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, entitlement_id, event_type, cloud_event_type, "
                        + "actor_id, units_delta, payload_json, correlation_id, recorded_at "
                        + "FROM rj_stirling_pdf_billing_usage_f20 "
                        + "WHERE tenant_id = ? ORDER BY recorded_at ASC";
        List<UsageLedgerRecord> entries = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(
                            new UsageLedgerRecord(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("entitlement_id"),
                                    rs.getString("event_type"),
                                    rs.getString("cloud_event_type"),
                                    rs.getString("actor_id"),
                                    rs.getLong("units_delta"),
                                    rs.getString("payload_json"),
                                    rs.getString("correlation_id"),
                                    toInstant(rs.getTimestamp("recorded_at"))));
                }
            }
            return entries;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query billing usage ledger", ex);
        }
    }

    private static BillingEntitlementRecord mapEntitlement(ResultSet rs) throws SQLException {
        return new BillingEntitlementRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("plan_tier"),
                rs.getString("billing_period"),
                rs.getLong("monthly_quota_units"),
                rs.getLong("consumed_units"),
                rs.getLong("overage_units"),
                rs.getBoolean("hard_cap_enabled"),
                rs.getString("entitlement_status"),
                rs.getString("stripe_customer_ref"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static String tenantIdemKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }
}
