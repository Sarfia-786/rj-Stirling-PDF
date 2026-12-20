package stirling.software.SPDF.r40integration;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F40 (Final Platform Integration). */
public final class R40IntegrationModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE =
            "urn:rj-stirling-pdf:r43-f40:platform-integration";
    public static final String CLOUDEVENT_TYPE =
            "stirling.pdf.r43.f40.platform_integration.changed";

    private R40IntegrationModels() {}

    public record ModuleEdge(String fromModule, String toModule) {}

    public record PlatformIntegrationRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String manifestName,
            String rolloutStage,
            int healthQuorumPct,
            List<String> moduleNodes,
            List<ModuleEdge> moduleEdges,
            String attestationHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateIntegrationRequest(
            String idempotencyKey,
            String manifestName,
            String rolloutStage,
            Integer healthQuorumPct,
            List<String> moduleNodes,
            List<ModuleEdge> moduleEdges,
            String status) {}

    public record UpdateIntegrationRequest(
            Long expectedVersion,
            String manifestName,
            String rolloutStage,
            Integer healthQuorumPct,
            List<String> moduleNodes,
            List<ModuleEdge> moduleEdges,
            String status) {}

    public record CreateIntegrationResult(
            PlatformIntegrationRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String integrationId,
            String operation,
            String actorId,
            String idempotencyKey,
            int healthQuorumPct,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long averageQuorumPct,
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
