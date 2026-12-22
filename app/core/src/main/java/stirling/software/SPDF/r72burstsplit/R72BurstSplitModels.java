package stirling.software.SPDF.r72burstsplit;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F72 (Automated Invoice/Check Burst Splitter). */
public final class R72BurstSplitModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f72:burst-splitter";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f72.burst_splitter.changed";

    private R72BurstSplitModels() {}

    public record BurstSplitRuleRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String ruleName,
            String documentClass,
            String splitTrigger,
            int maxPagesPerBurst,
            boolean extractVendorKey,
            String splitHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateBurstSplitRuleRequest(
            String idempotencyKey,
            String ruleName,
            String documentClass,
            String splitTrigger,
            Integer maxPagesPerBurst,
            Boolean extractVendorKey,
            String status) {}

    public record UpdateBurstSplitRuleRequest(
            Long expectedVersion,
            String ruleName,
            String documentClass,
            String splitTrigger,
            Integer maxPagesPerBurst,
            Boolean extractVendorKey,
            String status) {}

    public record CreateBurstSplitRuleResult(
            BurstSplitRuleRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String ruleId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxPagesPerBurst,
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
