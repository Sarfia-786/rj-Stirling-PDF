package stirling.software.SPDF.r60mcpserver;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F60. */
public final class R60McpServerModels {

    private R60McpServerModels() {}

    public enum TransportMode {
        STDIO,
        SSE_HTTP,
        STREAMABLE_HTTP
    }

    public enum ToolStatus {
        ENABLED,
        SANDBOX_ONLY,
        DISABLED
    }

    public record CreateMcpToolRequest(
            String toolName,
            String transportMode,
            Integer maxPagesPerCall,
            Boolean requireHumanApproval,
            String idempotencyKey) {}

    public record UpdateMcpToolRequest(
            String toolName,
            String transportMode,
            Integer maxPagesPerCall,
            Boolean requireHumanApproval,
            String status,
            Integer version) {}

    public record McpToolRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String toolName,
            TransportMode transportMode,
            int maxPagesPerCall,
            boolean requireHumanApproval,
            String manifestHmac,
            ToolStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String mcpToolId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxPagesPerCall,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String time,
            String datacontenttype,
            String tenantid,
            String correlationid,
            Map<String, Object> data) {}

    public record ApiErrorBody(
            String code,
            String message,
            boolean retryable,
            boolean degradedFallbackUsed,
            String correlationId,
            String timestamp) {}

    public record ServiceResult<T>(int httpStatus, T body, boolean replayed) {}

    public static class R60McpServerException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R60McpServerException(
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
