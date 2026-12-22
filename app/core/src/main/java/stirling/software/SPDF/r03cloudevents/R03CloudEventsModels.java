package stirling.software.SPDF.r03cloudevents;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models and request/response records for R43-F13 (R03 CloudEvents & Durable
 * Workflow Bridge).
 */
public final class R03CloudEventsModels {

    private R03CloudEventsModels() {}

    public static final String CLOUDEVENTS_SPEC_VERSION = "1.0";
    public static final String DEFAULT_EVENT_TYPE =
            "com.signet.r43.r03_cloudevents_durable_workflow_bridge.v1";
    public static final String DEFAULT_SOURCE = "urn:stirling:pdf:r03-cloudevents-bridge";
    public static final String DATA_CONTENT_TYPE = "application/json";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RETRYING = "RETRYING";
    public static final String STATUS_DELIVERED = "DELIVERED";
    public static final String STATUS_DEAD_LETTERED = "DEAD_LETTERED";

    /**
     * Durable CloudEvents 1.0 outbox record with cryptographic integrity and optimistic version.
     */
    public record OutboxEventRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String specVersion,
            String eventType,
            String source,
            String subject,
            String targetUrl,
            String dataContentType,
            String payloadJson,
            String payloadSha256,
            String hmacSignature,
            String status,
            int attemptCount,
            Instant nextRetryAt,
            long version,
            boolean degradedMode,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    /** Request payload to enqueue a new CloudEvents 1.0 durable outbox event. */
    public record EnqueueRequest(
            String idempotencyKey,
            String eventType,
            String source,
            String subject,
            String targetUrl,
            Map<String, Object> payload) {}

    /** Request payload to record a delivery attempt and transition outbox state with OCC. */
    public record DispatchUpdateRequest(
            Long expectedVersion,
            String status,
            Integer httpStatus,
            String errorMessage,
            Long latencyMs) {}

    /** Individual delivery attempt record tied via ON DELETE CASCADE to its outbox event. */
    public record DeliveryAttemptRecord(
            String id,
            String outboxId,
            String tenantId,
            int attemptNumber,
            Integer httpStatus,
            String outcome,
            long latencyMs,
            String errorMessage,
            String attemptedBy,
            Instant attemptedAt) {}

    /** Per-tenant + per-target sliding-window circuit breaker state snapshot. */
    public record CircuitBreakerState(
            String tenantId,
            String targetKey,
            String state,
            int recentFailureCount,
            Instant openedUntil,
            boolean degradedMode) {}

    /** Append-only immutable usage ledger entry retained independently of outbox deletions. */
    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String principalId,
            String operation,
            String outboxId,
            int statusCode,
            long latencyMs,
            int payloadBytes,
            boolean degradedMode,
            String correlationId,
            Instant recordedAt) {}

    /** Aggregated tenant outbox operational summary. */
    public record OutboxSummary(
            String tenantId,
            int totalEvents,
            int pendingCount,
            int retryingCount,
            int deliveredCount,
            int deadLetteredCount,
            int degradedCount,
            List<CircuitBreakerState> openCircuits) {

        public OutboxSummary {
            openCircuits = openCircuits == null ? List.of() : List.copyOf(openCircuits);
        }
    }

    /** Internal result distinguishing fresh enqueue (201) from idempotent replay (200). */
    public record EnqueueOutcome(OutboxEventRecord event, boolean idempotentReplay) {}

    /** Outcome of a dispatch update combining the updated event, delivery record, and circuit. */
    public record DispatchOutcome(
            OutboxEventRecord event, DeliveryAttemptRecord delivery, CircuitBreakerState circuit) {}
}
