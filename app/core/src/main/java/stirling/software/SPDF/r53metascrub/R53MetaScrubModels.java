package stirling.software.SPDF.r53metascrub;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F53 (Metadata, XMP, JS & Embedded-File Scrub). */
public final class R53MetaScrubModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f53:metadata-scrub";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f53.metadata_scrub.changed";

    private R53MetaScrubModels() {}

    public record MetaScrubRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String profileName,
            boolean stripXmp,
            boolean stripJavascript,
            boolean stripEmbeddedFiles,
            boolean stripAnnotations,
            String scrubLevel,
            String scrubProofHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateMetaScrubRequest(
            String idempotencyKey,
            String profileName,
            Boolean stripXmp,
            Boolean stripJavascript,
            Boolean stripEmbeddedFiles,
            Boolean stripAnnotations,
            String scrubLevel,
            String status) {}

    public record UpdateMetaScrubRequest(
            Long expectedVersion,
            String profileName,
            Boolean stripXmp,
            Boolean stripJavascript,
            Boolean stripEmbeddedFiles,
            Boolean stripAnnotations,
            String scrubLevel,
            String status) {}

    public record CreateMetaScrubResult(
            MetaScrubRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String scrubId,
            String operation,
            String actorId,
            String idempotencyKey,
            int flagsEnabledCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long totalFlagsApplied,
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
