package stirling.software.SPDF.r38webapp;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain records and API error exception for R43-F38 (Standalone Web Application). */
public final class R38WebAppModels {

    private R38WebAppModels() {}

    public record WebAppRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String appSlug,
            String customOrigin,
            String bundleVersion,
            String themeMode,
            String cspPolicySha256,
            List<String> enabledModules,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {

        public WebAppRecord {
            enabledModules = enabledModules == null ? List.of() : List.copyOf(enabledModules);
        }
    }

    public record CreateWebAppRequest(
            String appSlug,
            String customOrigin,
            String bundleVersion,
            String themeMode,
            String cspPolicy,
            List<String> enabledModules,
            String status) {}

    public record UpdateWebAppRequest(
            String customOrigin,
            String bundleVersion,
            String themeMode,
            String cspPolicy,
            List<String> enabledModules,
            String status,
            Long expectedVersion) {}

    public record CreateWebAppResult(WebAppRecord webApp, boolean replayed) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String webAppId,
            String operation,
            String actorId,
            String idempotencyKey,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> countsByOperation,
            Map<String, Long> countsByStatus,
            List<UsageEntry> recentEntries) {

        public UsageSummaryResponse {
            countsByOperation =
                    countsByOperation == null ? Map.of() : Map.copyOf(countsByOperation);
            countsByStatus = countsByStatus == null ? Map.of() : Map.copyOf(countsByStatus);
            recentEntries = recentEntries == null ? List.of() : List.copyOf(recentEntries);
        }
    }

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String time,
            String datacontenttype,
            String subject,
            Map<String, Object> data) {

        public CloudEventEnvelope {
            data = data == null ? Map.of() : Map.copyOf(data);
        }
    }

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
