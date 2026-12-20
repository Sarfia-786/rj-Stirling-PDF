package stirling.software.SPDF.batchops;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class BatchWatermarkBatesModels {

    private BatchWatermarkBatesModels() {}

    public record BatchStep(
            String stepId, String operation, List<String> dependsOn, Map<String, String> params) {

        public BatchStep {
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            params = params == null ? Map.of() : Map.copyOf(params);
        }
    }

    public record BatchJobRequest(
            String idempotencyKey,
            List<String> documentsBase64,
            String watermarkText,
            String batesPrefix,
            long batesStart,
            int batesDigits,
            List<BatchStep> steps) {

        public BatchJobRequest {
            documentsBase64 = documentsBase64 == null ? List.of() : List.copyOf(documentsBase64);
            steps = steps == null ? List.of() : List.copyOf(steps);
        }
    }

    public record BatchJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String batesPrefix,
            long batesStart,
            long batesEnd,
            int totalPages,
            String outputSha256,
            String outputHmac,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            String watermarkText,
            String actorId,
            Instant createdAt,
            Instant updatedAt) {}

    public record BatchAuditEntry(
            String auditId,
            String jobId,
            String tenantId,
            String eventType,
            String actorId,
            String detail,
            String entrySha256,
            Instant occurredAt) {}

    public record TenantUsageSnapshot(
            String tenantId,
            long jobsExecuted,
            long pagesProcessed,
            long jobsDeleted,
            long maxJobsQuota,
            long maxPagesQuota,
            boolean degradedModeActive,
            Instant capturedAt) {}

    public record BatchJobExecutionResult(
            BatchJobRecord record,
            boolean replayed,
            List<BatchAuditEntry> auditTrail,
            String eventType) {

        public BatchJobExecutionResult {
            auditTrail = auditTrail == null ? List.of() : List.copyOf(auditTrail);
        }
    }

    public record SealJobRequest(long expectedVersion, String sealReason) {}

    public record DegradedModeRequest(boolean enabled) {}

    public static final class ConflictException extends RuntimeException {

        private final String errorCode;

        public ConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class NotFoundException extends RuntimeException {

        private final String errorCode;

        public NotFoundException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class QuotaExceededException extends RuntimeException {

        private final String errorCode;

        public QuotaExceededException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class ForbiddenTenantException extends RuntimeException {

        private final String errorCode;

        public ForbiddenTenantException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }
}
