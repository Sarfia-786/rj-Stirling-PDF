package stirling.software.SPDF.r71slideweb;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F71 (R30/R05 Slide & Web-Asset PDF Importer). */
public final class R71SlideWebModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f71:slide-web-importer";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f71.slide_web_import.changed";

    private R71SlideWebModels() {}

    public record SlideWebImportRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String jobName,
            String sourceType,
            String sourceUri,
            int renderDpi,
            boolean preserveHyperlinks,
            String importHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateSlideWebImportRequest(
            String idempotencyKey,
            String jobName,
            String sourceType,
            String sourceUri,
            Integer renderDpi,
            Boolean preserveHyperlinks,
            String status) {}

    public record UpdateSlideWebImportRequest(
            Long expectedVersion,
            String jobName,
            String sourceUri,
            Integer renderDpi,
            Boolean preserveHyperlinks,
            String status) {}

    public record CreateSlideWebImportResult(
            SlideWebImportRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String jobId,
            String operation,
            String actorId,
            String idempotencyKey,
            int renderDpi,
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
