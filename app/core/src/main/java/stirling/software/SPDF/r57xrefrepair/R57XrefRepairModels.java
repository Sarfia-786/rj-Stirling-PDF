package stirling.software.SPDF.r57xrefrepair;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F57. */
public final class R57XrefRepairModels {

    private R57XrefRepairModels() {}

    public enum RepairMode {
        XREF_REBUILD,
        STREAM_RECOVER,
        TRUNCATION_SALVAGE,
        DEEP_HEURISTIC
    }

    public enum RepairStatus {
        QUEUED,
        REPAIRED,
        PARTIAL,
        UNRECOVERABLE
    }

    public record CreateXrefRepairRequest(
            String sourceDocSha256,
            String repairMode,
            Integer recoveredObjectsCount,
            Boolean linearizeOutput,
            String idempotencyKey) {}

    public record UpdateXrefRepairRequest(
            String repairMode,
            Integer recoveredObjectsCount,
            Boolean linearizeOutput,
            String status,
            Integer version) {}

    public record XrefRepairRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String sourceDocSha256,
            RepairMode repairMode,
            int recoveredObjectsCount,
            boolean linearizeOutput,
            String repairHmac,
            RepairStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String repairId,
            String operation,
            String actorId,
            String idempotencyKey,
            int recoveredObjectsCount,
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

    public static class R57XrefRepairException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R57XrefRepairException(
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
