package stirling.software.SPDF.r64asyncgrpc;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F64. */
public final class R64AsyncGrpcModels {

    private R64AsyncGrpcModels() {}

    public enum PriorityClass {
        BULK,
        STANDARD,
        REALTIME_HIGH
    }

    public enum JobStatus {
        QUEUED,
        DISPATCHED,
        COMPLETED,
        FAILED
    }

    public record CreateAsyncGrpcJobRequest(
            String pipelineName,
            String inputS3Uri,
            String outputS3Uri,
            Integer workerConcurrency,
            String priorityClass,
            String idempotencyKey) {}

    public record UpdateAsyncGrpcJobRequest(
            String pipelineName,
            String inputS3Uri,
            String outputS3Uri,
            Integer workerConcurrency,
            String priorityClass,
            String status,
            Integer version) {}

    public record AsyncGrpcJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String pipelineName,
            String inputS3Uri,
            String outputS3Uri,
            int workerConcurrency,
            PriorityClass priorityClass,
            String jobHmac,
            JobStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String jobId,
            String operation,
            String actorId,
            String idempotencyKey,
            int workerConcurrency,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String time,
            String datacontenttype,
            String tenantid,
            String correlationid,
            Map<String, Object> data) {}

    public record ApiErrorBody(
            String code,
            String message,
            boolean retryable,
            boolean degradedFallbackUsed,
            String correlationId,
            String timestamp) {}

    public record ServiceResult<T>(int httpStatus, T body, boolean replayed) {}

    public static class R64AsyncGrpcException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R64AsyncGrpcException(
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
