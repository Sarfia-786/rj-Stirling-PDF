package stirling.software.SPDF.r55acroform;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F55. */
public final class R55AcroFormModels {

    private R55AcroFormModels() {}

    public enum FlattenMode {
        KEEP_INTERACTIVE,
        FLATTEN_APPEARANCE,
        FLATTEN_RASTER_LOCK
    }

    public enum FormStatus {
        DRAFT,
        PUBLISHED,
        FLATTENED,
        ARCHIVED
    }

    public record CreateAcroFormRequest(
            String formName,
            Integer fieldCount,
            String flattenMode,
            Boolean enableCalculationJs,
            String schemaSha256,
            String idempotencyKey) {}

    public record UpdateAcroFormRequest(
            String formName,
            Integer fieldCount,
            String flattenMode,
            Boolean enableCalculationJs,
            String schemaSha256,
            String status,
            Integer version) {}

    public record AcroFormTemplateRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String formName,
            int fieldCount,
            FlattenMode flattenMode,
            boolean enableCalculationJs,
            String schemaSha256,
            String formHmac,
            FormStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String formId,
            String operation,
            String actorId,
            String idempotencyKey,
            int fieldCount,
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

    public static class R55AcroFormException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R55AcroFormException(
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
