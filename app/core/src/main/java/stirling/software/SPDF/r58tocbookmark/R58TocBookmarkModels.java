package stirling.software.SPDF.r58tocbookmark;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F58. */
public final class R58TocBookmarkModels {

    private R58TocBookmarkModels() {}

    public enum BookmarkStatus {
        DRAFT,
        ACTIVE,
        ARCHIVED
    }

    public record CreateTocBookmarkRequest(
            String templateName,
            String headerPattern,
            String footerPattern,
            Integer tocDepth,
            Boolean autoDetectHeadings,
            String idempotencyKey) {}

    public record UpdateTocBookmarkRequest(
            String templateName,
            String headerPattern,
            String footerPattern,
            Integer tocDepth,
            Boolean autoDetectHeadings,
            String status,
            Integer version) {}

    public record TocBookmarkRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String templateName,
            String headerPattern,
            String footerPattern,
            int tocDepth,
            boolean autoDetectHeadings,
            String bookmarkHmac,
            BookmarkStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String bookmarkId,
            String operation,
            String actorId,
            String idempotencyKey,
            int tocDepth,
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

    public static class R58TocBookmarkException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R58TocBookmarkException(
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
