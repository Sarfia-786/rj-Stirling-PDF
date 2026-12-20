package stirling.software.SPDF.r66pageclean;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F66 (Multi-Page Blank, Skew & Dupe Cleaner). */
public final class R66PageCleanModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f66:page-cleaner";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f66.page_cleaner.changed";

    private R66PageCleanModels() {}

    public record PageCleanerRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String profileName,
            int blankThresholdPct,
            int maxSkewDegrees,
            String dedupMode,
            boolean dropBlankPages,
            String cleanupHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreatePageCleanerRequest(
            String idempotencyKey,
            String profileName,
            Integer blankThresholdPct,
            Integer maxSkewDegrees,
            String dedupMode,
            Boolean dropBlankPages,
            String status) {}

    public record UpdatePageCleanerRequest(
            Long expectedVersion,
            String profileName,
            Integer blankThresholdPct,
            Integer maxSkewDegrees,
            String dedupMode,
            Boolean dropBlankPages,
            String status) {}

    public record CreatePageCleanerResult(
            PageCleanerRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String profileId,
            String operation,
            String actorId,
            String idempotencyKey,
            int blankThresholdPct,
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
