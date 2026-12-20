package stirling.software.SPDF.r25flags;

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

import stirling.software.SPDF.r25flags.R25FlagsModels.CreateFlagOutcome;
import stirling.software.SPDF.r25flags.R25FlagsModels.FeatureFlagRecord;
import stirling.software.SPDF.r25flags.R25FlagsModels.FlagEvaluationResult;
import stirling.software.SPDF.r25flags.R25FlagsModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for R43-F25 feature flags, cascading evaluations, and immutable usage
 * ledger, with a thread-safe {@link ConcurrentHashMap} fallback for no-DataSource unit tests.
 */
@Repository
public class R25FlagsRepository {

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

    public static final class DuplicateFlagKeyException extends RuntimeException {
        public DuplicateFlagKeyException(String message) {
            super(message);
        }
    }

    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE =
            new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> OBJECT_MAP_TYPE =
            new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    // Fallback stores used only when DataSource is not configured (e.g., isolated unit tests).
    private final ConcurrentHashMap<String, FeatureFlagRecord> flagsById =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> flagIdByTenantAndIdempotency =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> flagIdByTenantAndKey =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<FlagEvaluationResult>>
            evaluationsByFlagId = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<UsageLedgerRecord> usageLedger =
            new CopyOnWriteArrayList<>();

    @Autowired
    public R25FlagsRepository(
            @Autowired(required = false) DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public R25FlagsRepository(ObjectMapper objectMapper) {
        this(null, objectMapper);
    }

    public CreateFlagOutcome createFlag(FeatureFlagRecord candidate) {
        if (dataSource != null) {
            return createFlagJdbc(candidate);
        }
        return createFlagInMemory(candidate);
    }

    public Optional<FeatureFlagRecord> findById(String tenantId, String id) {
        if (dataSource != null) {
            return findByIdJdbc(tenantId, id);
        }
        FeatureFlagRecord found = flagsById.get(id);
        if (found == null || !found.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(found);
    }

    public Optional<FeatureFlagRecord> findByIdAnyTenant(String id) {
        if (dataSource != null) {
            return findByIdAnyTenantJdbc(id);
        }
        return Optional.ofNullable(flagsById.get(id));
    }

    public List<FeatureFlagRecord> listByTenant(String tenantId) {
        if (dataSource != null) {
            return listByTenantJdbc(tenantId);
        }
        return flagsById.values().stream()
                .filter(f -> f.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(FeatureFlagRecord::createdAt).reversed())
                .toList();
    }

    public Optional<FeatureFlagRecord> updateFlag(
            String tenantId,
            String id,
            long expectedVersion,
            String description,
            boolean enabled,
            double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt,
            Instant updatedAt) {
        if (dataSource != null) {
            return updateFlagJdbc(
                    tenantId,
                    id,
                    expectedVersion,
                    description,
                    enabled,
                    rolloutPercentage,
                    targetingRules,
                    variants,
                    salt,
                    updatedAt);
        }
        return updateFlagInMemory(
                tenantId,
                id,
                expectedVersion,
                description,
                enabled,
                rolloutPercentage,
                targetingRules,
                variants,
                salt,
                updatedAt);
    }

    public boolean deleteFlag(String tenantId, String id) {
        if (dataSource != null) {
            return deleteFlagJdbc(tenantId, id);
        }
        return deleteFlagInMemory(tenantId, id);
    }

    public void saveEvaluation(FlagEvaluationResult evaluation) {
        if (dataSource != null) {
            saveEvaluationJdbc(evaluation);
            return;
        }
        evaluationsByFlagId
                .computeIfAbsent(evaluation.flagId(), k -> new CopyOnWriteArrayList<>())
                .add(evaluation);
    }

    public List<FlagEvaluationResult> listEvaluationsByFlag(String tenantId, String flagId) {
        if (dataSource != null) {
            return listEvaluationsByFlagJdbc(tenantId, flagId);
        }
        List<FlagEvaluationResult> list = evaluationsByFlagId.get(flagId);
        if (list == null) {
            return List.of();
        }
        return list.stream()
                .filter(e -> e.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(FlagEvaluationResult::evaluatedAt).reversed())
                .toList();
    }

    public void appendUsage(UsageLedgerRecord record) {
        if (dataSource != null) {
            appendUsageJdbc(record);
            return;
        }
        usageLedger.add(record);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        if (dataSource != null) {
            return listUsageJdbc(tenantId);
        }
        return usageLedger.stream()
                .filter(u -> u.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(UsageLedgerRecord::recordedAt).reversed())
                .toList();
    }

    // -------------------------------------------------------------------------
    // JDBC Implementation
    // -------------------------------------------------------------------------

    private CreateFlagOutcome createFlagJdbc(FeatureFlagRecord candidate) {
        Optional<FeatureFlagRecord> existingByIdem =
                findByTenantAndIdempotencyJdbc(candidate.tenantId(), candidate.idempotencyKey());
        if (existingByIdem.isPresent()) {
            FeatureFlagRecord existing = existingByIdem.get();
            if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                return new CreateFlagOutcome(existing, true);
            }
            throw new IdempotencyConflictException(
                    "IDEMPOTENCY_CONFLICT: idempotency key already used with a different payload");
        }

        Optional<FeatureFlagRecord> existingByKey =
                findByTenantAndFlagKeyJdbc(candidate.tenantId(), candidate.flagKey());
        if (existingByKey.isPresent()) {
            throw new DuplicateFlagKeyException(
                    "FLAG_KEY_CONFLICT: flagKey already exists for tenant: " + candidate.flagKey());
        }

        String sql =
                "INSERT INTO rj_stirling_pdf_experiment_assignments_f25 "
                        + "(id, tenant_id, idempotency_key, flag_key, description, enabled, "
                        + "rollout_percentage, targeting_rule_json, variants_json, salt, "
                        + "payload_sha256, version, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, candidate.id());
            ps.setString(2, candidate.tenantId());
            ps.setString(3, candidate.idempotencyKey());
            ps.setString(4, candidate.flagKey());
            ps.setString(5, candidate.description());
            ps.setBoolean(6, candidate.enabled());
            ps.setDouble(7, candidate.rolloutPercentage());
            ps.setString(8, toJson(candidate.targetingRules()));
            ps.setString(9, toJson(candidate.variants()));
            ps.setString(10, candidate.salt());
            ps.setString(11, candidate.payloadSha256());
            ps.setLong(12, candidate.version());
            ps.setString(13, candidate.createdBy());
            ps.setTimestamp(14, Timestamp.from(candidate.createdAt()));
            ps.setTimestamp(15, Timestamp.from(candidate.updatedAt()));
            ps.executeUpdate();
            return new CreateFlagOutcome(candidate, false);
        } catch (SQLException ex) {
            // Re-check for concurrent unique constraint race on (tenant_id, idempotency_key)
            Optional<FeatureFlagRecord> raced =
                    findByTenantAndIdempotencyJdbc(
                            candidate.tenantId(), candidate.idempotencyKey());
            if (raced.isPresent()) {
                if (raced.get().payloadSha256().equals(candidate.payloadSha256())) {
                    return new CreateFlagOutcome(raced.get(), true);
                }
                throw new IdempotencyConflictException(
                        "IDEMPOTENCY_CONFLICT: idempotency key already used with a different payload");
            }
            if (findByTenantAndFlagKeyJdbc(candidate.tenantId(), candidate.flagKey()).isPresent()) {
                throw new DuplicateFlagKeyException(
                        "FLAG_KEY_CONFLICT: flagKey already exists for tenant: "
                                + candidate.flagKey());
            }
            throw new IllegalStateException("Failed to insert feature flag", ex);
        }
    }

    private Optional<FeatureFlagRecord> findByTenantAndIdempotencyJdbc(
            String tenantId, String idempotencyKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, flag_key, description, enabled, "
                        + "rollout_percentage, targeting_rule_json, variants_json, salt, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_experiment_assignments_f25 "
                        + "WHERE tenant_id = ? AND idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapFlagRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query flag by idempotency key", ex);
        }
    }

    private Optional<FeatureFlagRecord> findByTenantAndFlagKeyJdbc(
            String tenantId, String flagKey) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, flag_key, description, enabled, "
                        + "rollout_percentage, targeting_rule_json, variants_json, salt, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_experiment_assignments_f25 "
                        + "WHERE tenant_id = ? AND flag_key = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, flagKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapFlagRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query flag by flag_key", ex);
        }
    }

    private Optional<FeatureFlagRecord> findByIdJdbc(String tenantId, String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, flag_key, description, enabled, "
                        + "rollout_percentage, targeting_rule_json, variants_json, salt, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_experiment_assignments_f25 "
                        + "WHERE tenant_id = ? AND id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapFlagRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find feature flag by id", ex);
        }
    }

    private Optional<FeatureFlagRecord> findByIdAnyTenantJdbc(String id) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, flag_key, description, enabled, "
                        + "rollout_percentage, targeting_rule_json, variants_json, salt, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_experiment_assignments_f25 WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapFlagRow(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find feature flag by id", ex);
        }
    }

    private List<FeatureFlagRecord> listByTenantJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, idempotency_key, flag_key, description, enabled, "
                        + "rollout_percentage, targeting_rule_json, variants_json, salt, "
                        + "payload_sha256, version, created_by, created_at, updated_at "
                        + "FROM rj_stirling_pdf_experiment_assignments_f25 "
                        + "WHERE tenant_id = ? ORDER BY created_at DESC";
        List<FeatureFlagRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapFlagRow(rs));
                }
            }
            return List.copyOf(out);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list feature flags", ex);
        }
    }

    private Optional<FeatureFlagRecord> updateFlagJdbc(
            String tenantId,
            String id,
            long expectedVersion,
            String description,
            boolean enabled,
            double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt,
            Instant updatedAt) {
        String sql =
                "UPDATE rj_stirling_pdf_experiment_assignments_f25 "
                        + "SET description = ?, enabled = ?, rollout_percentage = ?, "
                        + "targeting_rule_json = ?, variants_json = ?, salt = ?, "
                        + "version = version + 1, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, description);
            ps.setBoolean(2, enabled);
            ps.setDouble(3, rolloutPercentage);
            ps.setString(4, toJson(targetingRules));
            ps.setString(5, toJson(variants));
            ps.setString(6, salt);
            ps.setTimestamp(7, Timestamp.from(updatedAt));
            ps.setString(8, id);
            ps.setString(9, tenantId);
            ps.setLong(10, expectedVersion);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                Optional<FeatureFlagRecord> current = findByIdJdbc(tenantId, id);
                if (current.isPresent()) {
                    throw new VersionConflictException(
                            "VERSION_CONFLICT: expected version "
                                    + expectedVersion
                                    + " but current version is "
                                    + current.get().version());
                }
                return Optional.empty();
            }
            return findByIdJdbc(tenantId, id);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update feature flag", ex);
        }
    }

    private boolean deleteFlagJdbc(String tenantId, String id) {
        String sql =
                "DELETE FROM rj_stirling_pdf_experiment_assignments_f25 "
                        + "WHERE id = ? AND tenant_id = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete feature flag", ex);
        }
    }

    private void saveEvaluationJdbc(FlagEvaluationResult evaluation) {
        String sql =
                "INSERT INTO rj_stirling_pdf_flag_evaluations_f25 "
                        + "(id, flag_id, tenant_id, flag_key, subject_id, bucket, matched, "
                        + "variant, reason, attributes_json, evaluated_by, evaluated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, evaluation.evaluationId());
            ps.setString(2, evaluation.flagId());
            ps.setString(3, evaluation.tenantId());
            ps.setString(4, evaluation.flagKey());
            ps.setString(5, evaluation.subjectId());
            ps.setDouble(6, evaluation.bucket());
            ps.setBoolean(7, evaluation.matched());
            ps.setString(8, evaluation.variant());
            ps.setString(9, evaluation.reason());
            ps.setString(10, toJson(evaluation.targetingAttributes()));
            ps.setString(11, evaluation.evaluatedBy());
            ps.setTimestamp(12, Timestamp.from(evaluation.evaluatedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to persist flag evaluation", ex);
        }
    }

    private List<FlagEvaluationResult> listEvaluationsByFlagJdbc(String tenantId, String flagId) {
        String sql =
                "SELECT id, flag_id, tenant_id, flag_key, subject_id, bucket, matched, "
                        + "variant, reason, attributes_json, evaluated_by, evaluated_at "
                        + "FROM rj_stirling_pdf_flag_evaluations_f25 "
                        + "WHERE tenant_id = ? AND flag_id = ? ORDER BY evaluated_at DESC";
        List<FlagEvaluationResult> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, flagId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(
                            new FlagEvaluationResult(
                                    rs.getString("id"),
                                    rs.getString("flag_id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("flag_key"),
                                    rs.getString("subject_id"),
                                    rs.getDouble("bucket"),
                                    rs.getBoolean("matched"),
                                    rs.getString("variant"),
                                    rs.getString("reason"),
                                    fromJsonStringMap(rs.getString("attributes_json")),
                                    rs.getString("evaluated_by"),
                                    rs.getTimestamp("evaluated_at").toInstant()));
                }
            }
            return List.copyOf(out);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list flag evaluations", ex);
        }
    }

    private void appendUsageJdbc(UsageLedgerRecord record) {
        String sql =
                "INSERT INTO rj_stirling_pdf_flag_usage_f25 "
                        + "(id, tenant_id, flag_id, flag_key, action, actor_id, units, "
                        + "metadata_json, recorded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.id());
            ps.setString(2, record.tenantId());
            ps.setString(3, record.flagId());
            ps.setString(4, record.flagKey());
            ps.setString(5, record.action());
            ps.setString(6, record.actorId());
            ps.setLong(7, record.units());
            ps.setString(8, toJson(record.metadata()));
            ps.setTimestamp(9, Timestamp.from(record.recordedAt()));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append immutable usage ledger record", ex);
        }
    }

    private List<UsageLedgerRecord> listUsageJdbc(String tenantId) {
        String sql =
                "SELECT id, tenant_id, flag_id, flag_key, action, actor_id, units, "
                        + "metadata_json, recorded_at "
                        + "FROM rj_stirling_pdf_flag_usage_f25 "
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
                                    rs.getString("flag_id"),
                                    rs.getString("flag_key"),
                                    rs.getString("action"),
                                    rs.getString("actor_id"),
                                    rs.getLong("units"),
                                    fromJsonObjectMap(rs.getString("metadata_json")),
                                    rs.getTimestamp("recorded_at").toInstant()));
                }
            }
            return List.copyOf(out);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list usage ledger", ex);
        }
    }

    private FeatureFlagRecord mapFlagRow(ResultSet rs) throws SQLException {
        return new FeatureFlagRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("flag_key"),
                rs.getString("description"),
                rs.getBoolean("enabled"),
                rs.getDouble("rollout_percentage"),
                fromJsonStringMap(rs.getString("targeting_rule_json")),
                fromJsonStringList(rs.getString("variants_json")),
                rs.getString("salt"),
                rs.getString("payload_sha256"),
                rs.getLong("version"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    // -------------------------------------------------------------------------
    // In-Memory Fallback (No-DataSource Unit Tests)
    // -------------------------------------------------------------------------

    private synchronized CreateFlagOutcome createFlagInMemory(FeatureFlagRecord candidate) {
        String idemComposite = compositeKey(candidate.tenantId(), candidate.idempotencyKey());
        String existingId = flagIdByTenantAndIdempotency.get(idemComposite);
        if (existingId != null) {
            FeatureFlagRecord existing = flagsById.get(existingId);
            if (existing != null) {
                if (existing.payloadSha256().equals(candidate.payloadSha256())) {
                    return new CreateFlagOutcome(existing, true);
                }
                throw new IdempotencyConflictException(
                        "IDEMPOTENCY_CONFLICT: idempotency key already used with a different payload");
            }
        }

        String keyComposite = compositeKey(candidate.tenantId(), candidate.flagKey());
        if (flagIdByTenantAndKey.containsKey(keyComposite)) {
            throw new DuplicateFlagKeyException(
                    "FLAG_KEY_CONFLICT: flagKey already exists for tenant: " + candidate.flagKey());
        }

        flagsById.put(candidate.id(), candidate);
        flagIdByTenantAndIdempotency.put(idemComposite, candidate.id());
        flagIdByTenantAndKey.put(keyComposite, candidate.id());
        return new CreateFlagOutcome(candidate, false);
    }

    private synchronized Optional<FeatureFlagRecord> updateFlagInMemory(
            String tenantId,
            String id,
            long expectedVersion,
            String description,
            boolean enabled,
            double rolloutPercentage,
            Map<String, String> targetingRules,
            List<String> variants,
            String salt,
            Instant updatedAt) {
        FeatureFlagRecord current = flagsById.get(id);
        if (current == null || !current.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        if (current.version() != expectedVersion) {
            throw new VersionConflictException(
                    "VERSION_CONFLICT: expected version "
                            + expectedVersion
                            + " but current version is "
                            + current.version());
        }
        FeatureFlagRecord updated =
                new FeatureFlagRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.flagKey(),
                        description,
                        enabled,
                        rolloutPercentage,
                        Map.copyOf(targetingRules),
                        List.copyOf(variants),
                        salt,
                        current.payloadSha256(),
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        updatedAt);
        flagsById.put(id, updated);
        return Optional.of(updated);
    }

    private synchronized boolean deleteFlagInMemory(String tenantId, String id) {
        FeatureFlagRecord current = flagsById.get(id);
        if (current == null || !current.tenantId().equals(tenantId)) {
            return false;
        }
        flagsById.remove(id);
        flagIdByTenantAndIdempotency.remove(
                compositeKey(current.tenantId(), current.idempotencyKey()));
        flagIdByTenantAndKey.remove(compositeKey(current.tenantId(), current.flagKey()));
        evaluationsByFlagId.remove(id); // Emulate ON DELETE CASCADE
        return true;
    }

    private static String compositeKey(String tenantId, String second) {
        return tenantId + "\u0000" + second;
    }

    // -------------------------------------------------------------------------
    // Jackson 3 JSON helpers
    // -------------------------------------------------------------------------

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON payload", ex);
        }
    }

    private Map<String, String> fromJsonStringMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> parsed = objectMapper.readValue(raw, STRING_MAP_TYPE);
            return parsed == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(parsed));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize JSON map", ex);
        }
    }

    private List<String> fromJsonStringList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(raw, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize JSON list", ex);
        }
    }

    private Map<String, Object> fromJsonObjectMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(raw, OBJECT_MAP_TYPE);
            return parsed == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(parsed));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize JSON object map", ex);
        }
    }
}
