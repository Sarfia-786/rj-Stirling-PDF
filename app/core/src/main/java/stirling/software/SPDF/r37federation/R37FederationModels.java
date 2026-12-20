package stirling.software.SPDF.r37federation;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models, DTOs, CloudEvents 1.0 envelope, and API error type for R43-F37. */
public final class R37FederationModels {

    private R37FederationModels() {}

    public record FederatedShareRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String targetOrgId,
            String datasetSlug,
            String accessScope,
            int revenueShareBps,
            String manifestSha256,
            String shareTokenHmac,
            Instant expiresAt,
            String status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateShareRequest(
            String targetOrgId,
            String datasetSlug,
            String accessScope,
            Integer revenueShareBps,
            String manifestSha256,
            Instant expiresAt) {}

    public record UpdateShareRequest(
            Integer expectedVersion,
            String accessScope,
            Integer revenueShareBps,
            String status,
            Instant expiresAt) {}

    public record CreateShareResult(FederatedShareRecord share, boolean replayed) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String shareId,
            String operation,
            String actorId,
            String idempotencyKey,
            int revenueShareBps,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalEvents,
            long createCount,
            long replayCount,
            long updateCount,
            long deleteCount,
            long readCount,
            long totalRevenueShareBps,
            List<UsageEntry> recentEvents) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String time,
            String datacontenttype,
            String subject,
            Map<String, Object> data) {}

    public static class ApiErrorException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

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
