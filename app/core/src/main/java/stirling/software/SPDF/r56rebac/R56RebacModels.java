package stirling.software.SPDF.r56rebac;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F56 (R22 ReBAC Workspace & Audit Trail). */
public final class R56RebacModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f56:rebac-workspace";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f56.rebac_tuple.changed";

    private R56RebacModels() {}

    public record RebacTupleRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String namespace,
            String objectId,
            String relation,
            String subjectRef,
            String auditChainHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateRebacTupleRequest(
            String idempotencyKey,
            String namespace,
            String objectId,
            String relation,
            String subjectRef,
            String status) {}

    public record UpdateRebacTupleRequest(Long expectedVersion, String relation, String status) {}

    public record CreateRebacTupleResult(
            RebacTupleRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String tupleId,
            String operation,
            String actorId,
            String idempotencyKey,
            String relation,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            List<UsageEntry> recentEntries) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            String tenantid,
            Map<String, Object> data) {}

    public static final class ApiErrorException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public ApiErrorException(int httpStatus, String errorCode, String message) {
            this(httpStatus, errorCode, message, false);
        }

        public ApiErrorException(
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
