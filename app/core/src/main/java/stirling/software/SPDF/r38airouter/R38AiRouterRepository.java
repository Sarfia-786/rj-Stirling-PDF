package stirling.software.SPDF.r38airouter;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRouterTenantUsage;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingAuditTransition;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingTraceRecord;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.DlpViolation;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * JDBC-backed repository for R38 AI routing traces and SHA-256 audit chains with automatic DDL
 * initialization and a thread-safe in-memory mirror when no DataSource bean is active.
 */
@Repository
public class R38AiRouterRepository {

    public static final String EVENT_TYPE =
            "com.signet.r43.r38_unified_ai_router_dlp_guardrails.v1";

    private static final String DDL_TRACES =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ai_routing_traces_f10 (
                id VARCHAR(64) PRIMARY KEY,
                tenant_id VARCHAR(128) NOT NULL,
                idempotency_key VARCHAR(128) NOT NULL,
                payload_sha256 VARCHAR(64) NOT NULL,
                state VARCHAR(32) NOT NULL,
                version BIGINT NOT NULL,
                selected_model VARCHAR(128) NOT NULL,
                provider VARCHAR(64) NOT NULL,
                estimated_cost_usd DOUBLE PRECISION NOT NULL,
                estimated_latency_ms INT NOT NULL,
                quality_score DOUBLE PRECISION NOT NULL,
                dlp_blocked BOOLEAN NOT NULL,
                dlp_findings_count INT NOT NULL,
                dlp_mode VARCHAR(16) NOT NULL,
                sanitized_prompt TEXT,
                dlp_findings_json TEXT,
                routing_receipt_hmac VARCHAR(64) NOT NULL,
                audit_checksum VARCHAR(64) NOT NULL,
                degraded_fallback_used BOOLEAN NOT NULL,
                latency_ms BIGINT NOT NULL,
                created_by VARCHAR(128) NOT NULL,
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                CONSTRAINT uq_r38_ai_routing_traces_f10_tenant_idem UNIQUE (tenant_id, idempotency_key)
            )
            """;

    private static final String DDL_AUDIT =
            """
            CREATE TABLE IF NOT EXISTS rj_stirling_pdf_ai_routing_audit_f10 (
                id VARCHAR(64) PRIMARY KEY,
                trace_id VARCHAR(64) NOT NULL,
                tenant_id VARCHAR(128) NOT NULL,
                sequence_no INT NOT NULL,
                previous_state VARCHAR(32),
                new_state VARCHAR(32) NOT NULL,
                actor_id VARCHAR(128) NOT NULL,
                reason VARCHAR(512),
                previous_hash VARCHAR(64) NOT NULL,
                entry_hash VARCHAR(64) NOT NULL,
                occurred_at TIMESTAMP NOT NULL,
                CONSTRAINT fk_r38_ai_routing_audit_f10_trace
                    FOREIGN KEY (trace_id)
                    REFERENCES rj_stirling_pdf_ai_routing_traces_f10 (id)
                    ON DELETE CASCADE,
                CONSTRAINT uq_r38_ai_routing_audit_f10_trace_seq UNIQUE (trace_id, sequence_no)
            )
            """;

    private static final TypeReference<List<DlpViolation>> DLP_LIST_TYPE = new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);
    private final Object memoryLock = new Object();
    private final ConcurrentHashMap<String, AiRoutingTraceRecord> memoryTraces =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> memoryIdempotencyIndex =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<AiRoutingAuditTransition>> memoryAudits =
            new ConcurrentHashMap<>();

    @Autowired
    public R38AiRouterRepository(
            ObjectProvider<DataSource> dataSourceProvider, ObjectMapper objectMapper) {
        this(
                dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable(),
                objectMapper == null ? new ObjectMapper() : objectMapper);
    }

    public R38AiRouterRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public static final class DuplicateIdempotencyException extends RuntimeException {
        public DuplicateIdempotencyException(String message) {
            super(message);
        }
    }

    public static final class OptimisticLockException extends RuntimeException {
        public OptimisticLockException(String message) {
            super(message);
        }
    }

    public static final class TraceNotFoundException extends RuntimeException {
        public TraceNotFoundException(String message) {
            super(message);
        }
    }

    public AiRoutingTraceRecord createTrace(
            AiRoutingTraceRecord trace, AiRoutingAuditTransition initialAudit) {
        Objects.requireNonNull(trace, "trace must not be null");
        Objects.requireNonNull(initialAudit, "initialAudit must not be null");

        if (dataSource == null) {
            synchronized (memoryLock) {
                String compositeKey = compositeIdemKey(trace.tenantId(), trace.idempotencyKey());
                if (memoryIdempotencyIndex.containsKey(compositeKey)) {
                    throw new DuplicateIdempotencyException(
                            "Duplicate idempotency key for tenant: " + trace.idempotencyKey());
                }
                memoryTraces.put(trace.id(), trace);
                memoryIdempotencyIndex.put(compositeKey, trace.id());
                List<AiRoutingAuditTransition> list = new ArrayList<>();
                list.add(initialAudit);
                memoryAudits.put(trace.id(), list);
                return trace;
            }
        }

        try (Connection conn = openInitializedConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps =
                        conn.prepareStatement(
                                """
                                INSERT INTO rj_stirling_pdf_ai_routing_traces_f10 (
                                    id, tenant_id, idempotency_key, payload_sha256, state, version,
                                    selected_model, provider, estimated_cost_usd, estimated_latency_ms,
                                    quality_score, dlp_blocked, dlp_findings_count, dlp_mode,
                                    sanitized_prompt, dlp_findings_json, routing_receipt_hmac,
                                    audit_checksum, degraded_fallback_used, latency_ms,
                                    created_by, created_at, updated_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                    ps.setString(1, trace.id());
                    ps.setString(2, trace.tenantId());
                    ps.setString(3, trace.idempotencyKey());
                    ps.setString(4, trace.payloadSha256());
                    ps.setString(5, trace.state());
                    ps.setLong(6, trace.version());
                    ps.setString(7, trace.selectedModel());
                    ps.setString(8, trace.provider());
                    ps.setDouble(9, trace.estimatedCostUsd());
                    ps.setInt(10, trace.estimatedLatencyMs());
                    ps.setDouble(11, trace.qualityScore());
                    ps.setBoolean(12, trace.dlpBlocked());
                    ps.setInt(13, trace.dlpFindingsCount());
                    ps.setString(14, trace.dlpMode());
                    ps.setString(15, trace.sanitizedPrompt());
                    ps.setString(16, serializeViolations(trace.dlpFindings()));
                    ps.setString(17, trace.routingReceiptHmac());
                    ps.setString(18, trace.auditChecksum());
                    ps.setBoolean(19, trace.degradedFallbackUsed());
                    ps.setLong(20, trace.latencyMs());
                    ps.setString(21, trace.createdBy());
                    ps.setTimestamp(22, Timestamp.from(trace.createdAt()));
                    ps.setTimestamp(23, Timestamp.from(trace.updatedAt()));
                    ps.executeUpdate();
                }

                insertAuditRow(conn, initialAudit);
                conn.commit();
                return trace;
            } catch (SQLException ex) {
                conn.rollback();
                if (isUniqueConstraintViolation(ex)) {
                    throw new DuplicateIdempotencyException(
                            "Duplicate idempotency key for tenant: " + trace.idempotencyKey());
                }
                throw new IllegalStateException("Failed to persist AI routing trace", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database connection failed while creating trace", ex);
        }
    }

    public Optional<AiRoutingTraceRecord> findById(String tenantId, String traceId) {
        if (dataSource == null) {
            AiRoutingTraceRecord rec = memoryTraces.get(traceId);
            if (rec != null && rec.tenantId().equals(tenantId)) {
                return Optional.of(rec);
            }
            return Optional.empty();
        }

        try (Connection conn = openInitializedConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                """
                                SELECT * FROM rj_stirling_pdf_ai_routing_traces_f10
                                WHERE id = ? AND tenant_id = ?
                                """)) {
            ps.setString(1, traceId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTraceRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to query AI routing trace by ID", ex);
        }
    }

    public Optional<String> findOwnerTenant(String traceId) {
        if (dataSource == null) {
            AiRoutingTraceRecord rec = memoryTraces.get(traceId);
            return rec == null ? Optional.empty() : Optional.of(rec.tenantId());
        }

        try (Connection conn = openInitializedConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                "SELECT tenant_id FROM rj_stirling_pdf_ai_routing_traces_f10 WHERE id = ?")) {
            ps.setString(1, traceId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.ofNullable(rs.getString("tenant_id"));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to resolve trace owner tenant", ex);
        }
    }

    public Optional<AiRoutingTraceRecord> findByTenantAndIdempotencyKey(
            String tenantId, String idempotencyKey) {
        if (dataSource == null) {
            String traceId = memoryIdempotencyIndex.get(compositeIdemKey(tenantId, idempotencyKey));
            if (traceId == null) {
                return Optional.empty();
            }
            AiRoutingTraceRecord rec = memoryTraces.get(traceId);
            return (rec != null && rec.tenantId().equals(tenantId))
                    ? Optional.of(rec)
                    : Optional.empty();
        }

        try (Connection conn = openInitializedConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                """
                                SELECT * FROM rj_stirling_pdf_ai_routing_traces_f10
                                WHERE tenant_id = ? AND idempotency_key = ?
                                """)) {
            ps.setString(1, tenantId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTraceRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to query AI routing trace by idempotency key", ex);
        }
    }

    public List<AiRoutingAuditTransition> findAuditTrail(String tenantId, String traceId) {
        if (dataSource == null) {
            synchronized (memoryLock) {
                AiRoutingTraceRecord trace = memoryTraces.get(traceId);
                if (trace == null || !trace.tenantId().equals(tenantId)) {
                    return List.of();
                }
                List<AiRoutingAuditTransition> entries = memoryAudits.get(traceId);
                return entries == null ? List.of() : List.copyOf(entries);
            }
        }

        try (Connection conn = openInitializedConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                """
                                SELECT * FROM rj_stirling_pdf_ai_routing_audit_f10
                                WHERE trace_id = ? AND tenant_id = ?
                                ORDER BY sequence_no ASC
                                """)) {
            ps.setString(1, traceId);
            ps.setString(2, tenantId);
            List<AiRoutingAuditTransition> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(
                            new AiRoutingAuditTransition(
                                    rs.getString("id"),
                                    rs.getString("trace_id"),
                                    rs.getString("tenant_id"),
                                    rs.getInt("sequence_no"),
                                    rs.getString("previous_state"),
                                    rs.getString("new_state"),
                                    rs.getString("actor_id"),
                                    rs.getString("reason"),
                                    rs.getString("previous_hash"),
                                    rs.getString("entry_hash"),
                                    rs.getTimestamp("occurred_at").toInstant()));
                }
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load AI routing audit trail", ex);
        }
    }

    public AiRoutingTraceRecord updateState(
            String tenantId,
            String traceId,
            long expectedVersion,
            String nextState,
            String newAuditChecksum,
            Instant updatedAt,
            AiRoutingAuditTransition auditEntry) {
        if (dataSource == null) {
            synchronized (memoryLock) {
                AiRoutingTraceRecord current = memoryTraces.get(traceId);
                if (current == null || !current.tenantId().equals(tenantId)) {
                    throw new TraceNotFoundException("Trace not found: " + traceId);
                }
                if (current.version() != expectedVersion) {
                    throw new OptimisticLockException(
                            "Expected version "
                                    + expectedVersion
                                    + " does not match current version "
                                    + current.version());
                }
                AiRoutingTraceRecord updated =
                        new AiRoutingTraceRecord(
                                current.id(),
                                current.tenantId(),
                                current.idempotencyKey(),
                                current.payloadSha256(),
                                nextState,
                                current.version() + 1L,
                                current.selectedModel(),
                                current.provider(),
                                current.estimatedCostUsd(),
                                current.estimatedLatencyMs(),
                                current.qualityScore(),
                                current.dlpBlocked(),
                                current.dlpFindingsCount(),
                                current.dlpMode(),
                                current.sanitizedPrompt(),
                                current.dlpFindings(),
                                current.routingReceiptHmac(),
                                newAuditChecksum,
                                current.degradedFallbackUsed(),
                                current.latencyMs(),
                                current.createdBy(),
                                current.createdAt(),
                                updatedAt,
                                current.eventType());
                memoryTraces.put(traceId, updated);
                memoryAudits.computeIfAbsent(traceId, k -> new ArrayList<>()).add(auditEntry);
                return updated;
            }
        }

        try (Connection conn = openInitializedConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updatedRows;
                try (PreparedStatement ps =
                        conn.prepareStatement(
                                """
                                UPDATE rj_stirling_pdf_ai_routing_traces_f10
                                SET state = ?, version = version + 1, audit_checksum = ?, updated_at = ?
                                WHERE id = ? AND tenant_id = ? AND version = ?
                                """)) {
                    ps.setString(1, nextState);
                    ps.setString(2, newAuditChecksum);
                    ps.setTimestamp(3, Timestamp.from(updatedAt));
                    ps.setString(4, traceId);
                    ps.setString(5, tenantId);
                    ps.setLong(6, expectedVersion);
                    updatedRows = ps.executeUpdate();
                }

                if (updatedRows == 0) {
                    conn.rollback();
                    if (findById(tenantId, traceId).isEmpty()) {
                        throw new TraceNotFoundException("Trace not found: " + traceId);
                    }
                    throw new OptimisticLockException("Version conflict updating trace " + traceId);
                }

                insertAuditRow(conn, auditEntry);
                conn.commit();
                return findById(tenantId, traceId)
                        .orElseThrow(
                                () -> new TraceNotFoundException("Trace not found: " + traceId));
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to update AI routing trace state", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database connection failed while updating trace", ex);
        }
    }

    public boolean deleteCascade(String tenantId, String traceId) {
        if (dataSource == null) {
            synchronized (memoryLock) {
                AiRoutingTraceRecord existing = memoryTraces.get(traceId);
                if (existing == null || !existing.tenantId().equals(tenantId)) {
                    return false;
                }
                memoryTraces.remove(traceId);
                memoryAudits.remove(traceId);
                memoryIdempotencyIndex.remove(
                        compositeIdemKey(existing.tenantId(), existing.idempotencyKey()));
                return true;
            }
        }

        try (Connection conn = openInitializedConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement delAudit =
                        conn.prepareStatement(
                                """
                                DELETE FROM rj_stirling_pdf_ai_routing_audit_f10
                                WHERE trace_id = ? AND tenant_id = ?
                                """)) {
                    delAudit.setString(1, traceId);
                    delAudit.setString(2, tenantId);
                    delAudit.executeUpdate();
                }
                int deleted;
                try (PreparedStatement delTrace =
                        conn.prepareStatement(
                                """
                                DELETE FROM rj_stirling_pdf_ai_routing_traces_f10
                                WHERE id = ? AND tenant_id = ?
                                """)) {
                    delTrace.setString(1, traceId);
                    delTrace.setString(2, tenantId);
                    deleted = delTrace.executeUpdate();
                }
                conn.commit();
                return deleted > 0;
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to cascade-delete AI routing trace", ex);
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database connection failed while deleting trace", ex);
        }
    }

    public AiRouterTenantUsage computeTenantUsage(String tenantId) {
        List<AiRoutingTraceRecord> traces = listByTenant(tenantId);
        long totalRoutes = traces.size();
        long activeRoutes = 0L;
        long blockedRoutes = 0L;
        long degradedRoutes = 0L;
        long totalDlpFindings = 0L;
        double totalEstimatedCostUsd = 0.0;
        long totalLatencyMs = 0L;
        Map<String, Long> byModel = new LinkedHashMap<>();

        for (AiRoutingTraceRecord rec : traces) {
            if ("ROUTED".equals(rec.state()) || "COMPLETED".equals(rec.state())) {
                activeRoutes++;
            }
            if (rec.dlpBlocked()) {
                blockedRoutes++;
            }
            if (rec.degradedFallbackUsed()) {
                degradedRoutes++;
            }
            totalDlpFindings += rec.dlpFindingsCount();
            totalEstimatedCostUsd += rec.estimatedCostUsd();
            totalLatencyMs += rec.latencyMs();
            byModel.merge(rec.selectedModel(), 1L, Long::sum);
        }

        double avgLatency = totalRoutes == 0L ? 0.0 : (double) totalLatencyMs / totalRoutes;
        return new AiRouterTenantUsage(
                tenantId,
                totalRoutes,
                activeRoutes,
                blockedRoutes,
                degradedRoutes,
                totalDlpFindings,
                Math.round(totalEstimatedCostUsd * 1_000_000.0) / 1_000_000.0,
                Math.round(avgLatency * 100.0) / 100.0,
                byModel,
                Instant.now());
    }

    public List<AiRoutingTraceRecord> listByTenant(String tenantId) {
        if (dataSource == null) {
            synchronized (memoryLock) {
                return memoryTraces.values().stream()
                        .filter(t -> t.tenantId().equals(tenantId))
                        .sorted(Comparator.comparing(AiRoutingTraceRecord::createdAt))
                        .toList();
            }
        }

        try (Connection conn = openInitializedConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                """
                                SELECT * FROM rj_stirling_pdf_ai_routing_traces_f10
                                WHERE tenant_id = ?
                                ORDER BY created_at ASC
                                """)) {
            ps.setString(1, tenantId);
            List<AiRoutingTraceRecord> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapTraceRow(rs));
                }
            }
            return List.copyOf(rows);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list AI routing traces for tenant", ex);
        }
    }

    private Connection openInitializedConnection() throws SQLException {
        Connection conn = dataSource.getConnection();
        if (schemaInitialized.compareAndSet(false, true)) {
            try (Statement st = conn.createStatement()) {
                st.execute(DDL_TRACES);
                st.execute(DDL_AUDIT);
            } catch (SQLException ex) {
                schemaInitialized.set(false);
                conn.close();
                throw ex;
            }
        }
        return conn;
    }

    private void insertAuditRow(Connection conn, AiRoutingAuditTransition audit)
            throws SQLException {
        try (PreparedStatement ps =
                conn.prepareStatement(
                        """
                        INSERT INTO rj_stirling_pdf_ai_routing_audit_f10 (
                            id, trace_id, tenant_id, sequence_no, previous_state, new_state,
                            actor_id, reason, previous_hash, entry_hash, occurred_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
            ps.setString(1, audit.id());
            ps.setString(2, audit.traceId());
            ps.setString(3, audit.tenantId());
            ps.setInt(4, audit.sequenceNo());
            ps.setString(5, audit.previousState());
            ps.setString(6, audit.newState());
            ps.setString(7, audit.actorId());
            ps.setString(8, audit.reason());
            ps.setString(9, audit.previousHash());
            ps.setString(10, audit.entryHash());
            ps.setTimestamp(11, Timestamp.from(audit.occurredAt()));
            ps.executeUpdate();
        }
    }

    private AiRoutingTraceRecord mapTraceRow(ResultSet rs) throws SQLException {
        return new AiRoutingTraceRecord(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("payload_sha256"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getString("selected_model"),
                rs.getString("provider"),
                rs.getDouble("estimated_cost_usd"),
                rs.getInt("estimated_latency_ms"),
                rs.getDouble("quality_score"),
                rs.getBoolean("dlp_blocked"),
                rs.getInt("dlp_findings_count"),
                rs.getString("dlp_mode"),
                rs.getString("sanitized_prompt"),
                deserializeViolations(rs.getString("dlp_findings_json")),
                rs.getString("routing_receipt_hmac"),
                rs.getString("audit_checksum"),
                rs.getBoolean("degraded_fallback_used"),
                rs.getLong("latency_ms"),
                rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                EVENT_TYPE);
    }

    private String serializeViolations(List<DlpViolation> violations) {
        try {
            return objectMapper.writeValueAsString(violations == null ? List.of() : violations);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize DLP findings", ex);
        }
    }

    private List<DlpViolation> deserializeViolations(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(rawJson, DLP_LIST_TYPE);
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private static String compositeIdemKey(String tenantId, String idempotencyKey) {
        return tenantId + "::" + idempotencyKey;
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        String state = ex.getSQLState();
        if (state != null && state.startsWith("23")) {
            return true;
        }
        String msg = ex.getMessage();
        return msg != null && msg.toLowerCase().contains("unique");
    }
}
