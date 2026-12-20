package stirling.software.SPDF.r39desktop;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error contract for R43-F39 Standalone Desktop Application. */
public final class R39DesktopModels {

    private R39DesktopModels() {}

    public record DesktopReleaseRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String platformTarget,
            String releaseChannel,
            String semver,
            String minOsVersion,
            String artifactUrl,
            String artifactSha256,
            String signatureHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateReleaseRequest(
            String platformTarget,
            String releaseChannel,
            String semver,
            String minOsVersion,
            String artifactUrl,
            String artifactSha256,
            String status) {}

    public record UpdateReleaseRequest(
            String minOsVersion,
            String artifactUrl,
            String artifactSha256,
            String status,
            Long expectedVersion) {}

    public record CreateReleaseResult(DesktopReleaseRecord release, boolean replayed) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String releaseId,
            String operation,
            String actorId,
            String idempotencyKey,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalEvents,
            Map<String, Long> operationCounts,
            List<UsageEntry> recentEntries) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {}

    public static class ApiErrorException extends RuntimeException {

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
