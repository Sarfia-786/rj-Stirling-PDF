package stirling.software.SPDF.r41redact;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F41 (Irreversible Stream+Raster Redact). */
public final class R41RedactModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE =
            "urn:rj-stirling-pdf:r43-f41:stream-raster-redact";
    public static final String CLOUDEVENT_TYPE =
            "stirling.pdf.r43.f41.stream_raster_redaction.changed";

    private R41RedactModels() {}

    public record RedactionRegion(int page, double x, double y, double width, double height) {}

    public record StreamRasterRedactionRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String documentName,
            String sourceDocSha256,
            String redactionMode,
            int rasterDpi,
            List<RedactionRegion> regions,
            String attestationHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateRedactionRequest(
            String idempotencyKey,
            String documentName,
            String sourceDocSha256,
            String redactionMode,
            Integer rasterDpi,
            List<RedactionRegion> regions,
            String status) {}

    public record UpdateRedactionRequest(
            Long expectedVersion,
            String documentName,
            String redactionMode,
            Integer rasterDpi,
            List<RedactionRegion> regions,
            String status) {}

    public record CreateRedactionResult(
            StreamRasterRedactionRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String redactionId,
            String operation,
            String actorId,
            String idempotencyKey,
            int rasterDpi,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long averageRasterDpi,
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
