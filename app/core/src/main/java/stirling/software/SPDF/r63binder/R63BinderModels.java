package stirling.software.SPDF.r63binder;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F63. */
public final class R63BinderModels {

    private R63BinderModels() {}

    public enum BinderMode {
        PDF_PORTFOLIO,
        MERGED_INDEXED,
        HYPERLINKED_ZIP
    }

    public enum BinderStatus {
        DRAFT,
        ASSEMBLED,
        SEALED,
        ARCHIVED
    }

    public record CreateBinderRequest(
            String binderTitle,
            String binderMode,
            Integer documentCount,
            Boolean includeBatesIndex,
            Boolean includeCoverTabs,
            String idempotencyKey) {}

    public record UpdateBinderRequest(
            String binderTitle,
            String binderMode,
            Integer documentCount,
            Boolean includeBatesIndex,
            Boolean includeCoverTabs,
            String status,
            Integer version) {}

    public record ClosingBinderRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String binderTitle,
            BinderMode binderMode,
            int documentCount,
            boolean includeBatesIndex,
            boolean includeCoverTabs,
            String manifestHmac,
            BinderStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String binderId,
            String operation,
            String actorId,
            String idempotencyKey,
            int documentCount,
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

    public static class R63BinderException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R63BinderException(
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
