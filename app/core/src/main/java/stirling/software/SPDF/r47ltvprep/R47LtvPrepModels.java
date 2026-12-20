package stirling.software.SPDF.r47ltvprep;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F47 (R33 Pre-Sign AcroForm & LTV Prep). */
public final class R47LtvPrepModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f47:ltv-prep";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f47.ltv_prep_job.changed";

    private R47LtvPrepModels() {}

    public record LtvPrepJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String documentName,
            int signatureFieldCount,
            String padesLevel,
            String tsaProfile,
            boolean embedDssRevocation,
            String prepDigestHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateLtvPrepJobRequest(
            String idempotencyKey,
            String documentName,
            Integer signatureFieldCount,
            String padesLevel,
            String tsaProfile,
            Boolean embedDssRevocation,
            String status) {}

    public record UpdateLtvPrepJobRequest(
            Long expectedVersion,
            String documentName,
            Integer signatureFieldCount,
            String padesLevel,
            String tsaProfile,
            Boolean embedDssRevocation,
            String status) {}

    public record CreateLtvPrepJobResult(
            LtvPrepJobRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String prepJobId,
            String operation,
            String actorId,
            String idempotencyKey,
            int signatureFieldCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            long totalSignatureFields,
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
