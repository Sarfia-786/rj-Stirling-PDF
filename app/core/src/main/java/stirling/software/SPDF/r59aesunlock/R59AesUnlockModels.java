package stirling.software.SPDF.r59aesunlock;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F59 (AES-256 Encryption & Policy Unlocker). */
public final class R59AesUnlockModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f59:aes-policy";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f59.aes_policy.changed";

    private R59AesUnlockModels() {}

    public record AesPolicyRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String policyName,
            String cipherSuite,
            boolean allowPrint,
            boolean allowCopy,
            boolean allowModify,
            String wrappedKeyEnvelope,
            String policyHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateAesPolicyRequest(
            String idempotencyKey,
            String policyName,
            String cipherSuite,
            Boolean allowPrint,
            Boolean allowCopy,
            Boolean allowModify,
            String status) {}

    public record UpdateAesPolicyRequest(
            Long expectedVersion,
            String policyName,
            Boolean allowPrint,
            Boolean allowCopy,
            Boolean allowModify,
            String status) {}

    public record CreateAesPolicyResult(
            AesPolicyRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String policyId,
            String operation,
            String actorId,
            String idempotencyKey,
            String cipherSuite,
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
