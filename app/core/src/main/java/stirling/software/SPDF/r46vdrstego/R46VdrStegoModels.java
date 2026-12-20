package stirling.software.SPDF.r46vdrstego;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F46 (R35 Dynamic VDR Watermark & Stego). */
public final class R46VdrStegoModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE =
            "urn:rj-stirling-pdf:r43-f46:vdr-watermark-stego";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f46.vdr_watermark.changed";

    private R46VdrStegoModels() {}

    public record VdrWatermarkRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String dealRoomId,
            String viewerEmail,
            String watermarkTemplate,
            int opacityPct,
            String stegoMode,
            String forensicTokenHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateVdrWatermarkRequest(
            String idempotencyKey,
            String dealRoomId,
            String viewerEmail,
            String watermarkTemplate,
            Integer opacityPct,
            String stegoMode,
            String status) {}

    public record UpdateVdrWatermarkRequest(
            Long expectedVersion,
            String watermarkTemplate,
            Integer opacityPct,
            String stegoMode,
            String status) {}

    public record CreateVdrWatermarkResult(
            VdrWatermarkRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String watermarkId,
            String operation,
            String actorId,
            String idempotencyKey,
            int opacityPct,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long averageOpacityPct,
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
