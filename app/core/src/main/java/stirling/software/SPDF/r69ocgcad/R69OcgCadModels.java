package stirling.software.SPDF.r69ocgcad;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F69 (Vector-to-CAD / Layer (OCG) Manager, Part of #6). */
public final class R69OcgCadModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f69:ocg-cad-layer";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f69.ocg_layer.changed";

    private R69OcgCadModels() {}

    public record OcgLayerRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String blueprintName,
            String exportFormat,
            int layerCount,
            boolean preserveScaleUnits,
            boolean flattenHiddenLayers,
            String ocgHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateOcgLayerRequest(
            String idempotencyKey,
            String blueprintName,
            String exportFormat,
            Integer layerCount,
            Boolean preserveScaleUnits,
            Boolean flattenHiddenLayers,
            String status) {}

    public record UpdateOcgLayerRequest(
            Long expectedVersion,
            String blueprintName,
            Integer layerCount,
            Boolean preserveScaleUnits,
            Boolean flattenHiddenLayers,
            String status) {}

    public record CreateOcgLayerResult(
            OcgLayerRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String layerId,
            String operation,
            String actorId,
            String idempotencyKey,
            int layerCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long totalLayersProcessed,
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
