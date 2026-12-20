package stirling.software.SPDF.r43wasmopfs;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F43 (Browser WASM+OPFS Zero-Upload Mode). */
public final class R43WasmOpfsModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f43:wasm-opfs";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f43.wasm_opfs_policy.changed";

    private R43WasmOpfsModels() {}

    public record WasmOpfsPolicyRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String policyName,
            String wasmModuleSha256,
            int opfsQuotaMb,
            String isolationMode,
            boolean zeroUploadEnforced,
            List<String> allowedOps,
            String policyHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateWasmOpfsPolicyRequest(
            String idempotencyKey,
            String policyName,
            String wasmModuleSha256,
            Integer opfsQuotaMb,
            String isolationMode,
            Boolean zeroUploadEnforced,
            List<String> allowedOps,
            String status) {}

    public record UpdateWasmOpfsPolicyRequest(
            Long expectedVersion,
            String policyName,
            String wasmModuleSha256,
            Integer opfsQuotaMb,
            String isolationMode,
            Boolean zeroUploadEnforced,
            List<String> allowedOps,
            String status) {}

    public record CreateWasmOpfsPolicyResult(
            WasmOpfsPolicyRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String policyId,
            String operation,
            String actorId,
            String idempotencyKey,
            int opfsQuotaMb,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long averageQuotaMb,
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
