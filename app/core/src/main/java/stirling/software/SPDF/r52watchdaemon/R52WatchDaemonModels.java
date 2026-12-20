package stirling.software.SPDF.r52watchdaemon;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F52. */
public final class R52WatchDaemonModels {

    private R52WatchDaemonModels() {}

    public enum SourceType {
        LOCAL_FOLDER,
        S3_BUCKET,
        CLOUDFLARE_R2,
        GCS_BUCKET
    }

    public enum DaemonStatus {
        ACTIVE,
        PAUSED,
        DRAINING
    }

    public record CreateWatchDaemonRequest(
            String daemonName,
            String sourceType,
            String sourceUri,
            Integer pollIntervalSec,
            Integer maxBatchSize,
            Boolean deleteOnSuccess,
            String idempotencyKey) {}

    public record UpdateWatchDaemonRequest(
            String daemonName,
            String sourceType,
            String sourceUri,
            Integer pollIntervalSec,
            Integer maxBatchSize,
            Boolean deleteOnSuccess,
            String status,
            Integer version) {}

    public record WatchDaemonRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String daemonName,
            SourceType sourceType,
            String sourceUri,
            int pollIntervalSec,
            int maxBatchSize,
            boolean deleteOnSuccess,
            String daemonHmac,
            DaemonStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String daemonId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxBatchSize,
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

    public static class R52WatchDaemonException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R52WatchDaemonException(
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
