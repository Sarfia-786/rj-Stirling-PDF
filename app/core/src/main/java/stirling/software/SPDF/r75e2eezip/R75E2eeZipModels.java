package stirling.software.SPDF.r75e2eezip;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F75 (R08 E2EE Encrypted Batch Archive). */
public final class R75E2eeZipModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f75:e2ee-batch-archive";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f75.e2ee_archive.changed";

    private R75E2eeZipModels() {}

    public record E2eeArchiveRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String archiveName,
            String cipherSuite,
            String kdfAlgorithm,
            int itemCount,
            int retentionDays,
            String archiveHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateE2eeArchiveRequest(
            String idempotencyKey,
            String archiveName,
            String cipherSuite,
            String kdfAlgorithm,
            Integer itemCount,
            Integer retentionDays,
            String status) {}

    public record UpdateE2eeArchiveRequest(
            Long expectedVersion,
            String archiveName,
            Integer itemCount,
            Integer retentionDays,
            String status) {}

    public record CreateE2eeArchiveResult(
            E2eeArchiveRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String archiveId,
            String operation,
            String actorId,
            String idempotencyKey,
            int itemCount,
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
