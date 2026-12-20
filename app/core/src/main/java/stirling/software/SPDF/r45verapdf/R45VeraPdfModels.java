package stirling.software.SPDF.r45verapdf;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F45 (VeraPDF-Certified PDF/A-1/2b/3b/4). */
public final class R45VeraPdfModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f45:verapdf-pdfa";
    public static final String CLOUDEVENT_TYPE =
            "stirling.pdf.r43.f45.verapdf_certification.changed";

    private R45VeraPdfModels() {}

    public record VeraPdfCertificationRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String documentName,
            String pdfaProfile,
            String iccColorProfile,
            boolean embedFonts,
            String xmpMetadataSha256,
            String certificationHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateCertificationRequest(
            String idempotencyKey,
            String documentName,
            String pdfaProfile,
            String iccColorProfile,
            Boolean embedFonts,
            String xmpMetadataSha256,
            String status) {}

    public record UpdateCertificationRequest(
            Long expectedVersion,
            String documentName,
            String pdfaProfile,
            String iccColorProfile,
            Boolean embedFonts,
            String status) {}

    public record CreateCertificationResult(
            VeraPdfCertificationRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String certificationId,
            String operation,
            String actorId,
            String idempotencyKey,
            String pdfaProfile,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            Map<String, Long> operationsByProfile,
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
