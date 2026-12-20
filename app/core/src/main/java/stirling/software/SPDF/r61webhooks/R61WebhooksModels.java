package stirling.software.SPDF.r61webhooks;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F61 (R03 CloudEvents & Webhook Pipeline). */
public final class R61WebhooksModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f61:webhook-pipeline";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f61.webhook_pipeline.changed";

    private R61WebhooksModels() {}

    public record WebhookPipelineRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String subscriptionName,
            String targetUrl,
            String eventFilter,
            int maxRetries,
            int timeoutMs,
            String signingSecretHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateWebhookRequest(
            String idempotencyKey,
            String subscriptionName,
            String targetUrl,
            String eventFilter,
            Integer maxRetries,
            Integer timeoutMs,
            String status) {}

    public record UpdateWebhookRequest(
            Long expectedVersion,
            String subscriptionName,
            String targetUrl,
            String eventFilter,
            Integer maxRetries,
            Integer timeoutMs,
            String status) {}

    public record CreateWebhookResult(
            WebhookPipelineRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String subscriptionId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxRetries,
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
