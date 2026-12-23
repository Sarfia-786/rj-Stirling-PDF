package stirling.software.SPDF.r42bates;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable domain models and error types for R43-F42 (Legal Bates Stamping & Slip-Sheets). */
public final class R42BatesModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE =
            "urn:rj-stirling-pdf:r43-f42:legal-bates-stamping-slip-sheets";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f42.bates_job.changed";

    public static final Set<String> VALID_STAMP_POSITIONS =
            Set.of("TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT");
    public static final Set<String> VALID_STATUSES =
            Set.of("QUEUED", "STAMPED", "VERIFIED", "REVOKED");

    private R42BatesModels() {}

    public record BatesJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String matterCode,
            String batesPrefix,
            long startNumber,
            int pageCount,
            int zeroPadWidth,
            String endBatesLabel,
            String stampPosition,
            boolean includeSlipSheets,
            String custodyHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateBatesJobRequest(
            String idempotencyKey,
            String matterCode,
            String batesPrefix,
            Long startNumber,
            Integer pageCount,
            Integer zeroPadWidth,
            String stampPosition,
            Boolean includeSlipSheets,
            String status) {}

    public record UpdateBatesJobRequest(
            Long expectedVersion,
            String matterCode,
            String batesPrefix,
            Long startNumber,
            Integer pageCount,
            Integer zeroPadWidth,
            String stampPosition,
            Boolean includeSlipSheets,
            String status) {}

    public record CreateBatesJobResult(
            BatesJobRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record BatesUsageEntry(
            String id,
            String tenantId,
            String batesJobId,
            String operation,
            String actorId,
            String idempotencyKey,
            int pageCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record BatesUsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long totalPagesProcessed,
            List<BatesUsageEntry> recentEntries) {}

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
