package stirling.software.SPDF.r80autoexec;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F80 (Autonomous Natural-Language AI Execution). */
public final class R80AutoExecModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f80:auto-nl-execution";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f80.auto_nl_plan.changed";

    private R80AutoExecModels() {}

    public record AutoNlPlanRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String planName,
            String nlPrompt,
            String executionMode,
            List<String> dagNodes,
            List<List<String>> dagEdges,
            boolean requireHumanApproval,
            String planHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateAutoNlPlanRequest(
            String idempotencyKey,
            String planName,
            String nlPrompt,
            String executionMode,
            List<String> dagNodes,
            List<List<String>> dagEdges,
            Boolean requireHumanApproval,
            String status) {}

    public record UpdateAutoNlPlanRequest(
            Long expectedVersion,
            String planName,
            String nlPrompt,
            Boolean requireHumanApproval,
            String status) {}

    public record CreateAutoNlPlanResult(
            AutoNlPlanRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String planId,
            String operation,
            String actorId,
            String idempotencyKey,
            int nodeCount,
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
