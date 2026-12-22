package stirling.software.SPDF.r70ramonly;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F70 (RAM-Only Zero-Disk Ephemeral Mode). */
public final class R70RamOnlyModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f70:ram-ephemeral";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f70.ram_ephemeral.changed";

    private R70RamOnlyModels() {}

    public record RamSessionPolicyRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String policyName,
            int maxHeapMb,
            int ttlSeconds,
            String wipeAlgorithm,
            boolean forbidSwapFallback,
            String attestationHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateRamSessionRequest(
            String idempotencyKey,
            String policyName,
            Integer maxHeapMb,
            Integer ttlSeconds,
            String wipeAlgorithm,
            Boolean forbidSwapFallback,
            String status) {}

    public record UpdateRamSessionRequest(
            Long expectedVersion,
            String policyName,
            Integer maxHeapMb,
            Integer ttlSeconds,
            String wipeAlgorithm,
            Boolean forbidSwapFallback,
            String status) {}

    public record CreateRamSessionResult(
            RamSessionPolicyRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String policyId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxHeapMb,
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
