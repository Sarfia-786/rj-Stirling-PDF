package stirling.software.SPDF.r49intakegate;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * Domain models, validation constants, CloudEvents 1.0 envelope, and typed exceptions for R43-F49
 * (R01/R34 Intake & Split-Boundary Gate).
 */
public final class R49IntakeGateModels {

    private R49IntakeGateModels() {}

    public static final int MIN_CONFIDENCE_THRESHOLD_PCT = 50;
    public static final int MAX_CONFIDENCE_THRESHOLD_PCT = 100;
    public static final int MIN_MAX_SPLIT_DOCUMENTS = 1;
    public static final int MAX_MAX_SPLIT_DOCUMENTS = 500;

    public static final Set<String> VALID_INTAKE_CHANNELS =
            Set.of("EMAIL_INGEST", "S3_DROP", "API_UPLOAD", "WATCHED_FOLDER");

    public static final Set<String> VALID_BOUNDARY_STRATEGIES =
            Set.of("QR_SEPARATOR", "BLANK_PAGE", "NEURAL_HEADER", "FIXED_PAGE_COUNT");

    public static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "PAUSED", "QUARANTINED");

    public static final String CLOUDEVENTS_SPEC_VERSION = "1.0";
    public static final String CLOUDEVENTS_SOURCE =
            "urn:stirling:pdf:r49:intake-split-boundary-gate";

    public record CreateGateRequest(
            String gateName,
            String intakeChannel,
            String boundaryStrategy,
            Integer confidenceThresholdPct,
            Integer maxSplitDocuments,
            Boolean quarantineOnLowConfidence,
            String gatePolicyHmac) {}

    public record UpdateGateRequest(
            String gateName,
            String intakeChannel,
            String boundaryStrategy,
            Integer confidenceThresholdPct,
            Integer maxSplitDocuments,
            Boolean quarantineOnLowConfidence,
            String gatePolicyHmac,
            String status,
            Integer expectedVersion) {}

    public record IntakeGateRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String gateName,
            String intakeChannel,
            String boundaryStrategy,
            int confidenceThresholdPct,
            int maxSplitDocuments,
            boolean quarantineOnLowConfidence,
            String gatePolicyHmac,
            String status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record IntakeUsageRecord(
            String id,
            String tenantId,
            String gateId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxSplitDocuments,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String datacontenttype,
            String time,
            String subject,
            String tenantid,
            String correlationid,
            Map<String, Object> data) {}

    public record GateMutationResult(
            IntakeGateRecord gate,
            boolean idempotentReplay,
            int httpStatus,
            CloudEventEnvelope event) {}

    public record ApiErrorResponse(
            String code,
            String message,
            boolean retryable,
            boolean degradedFallbackUsed,
            String correlationId,
            String timestamp) {}

    public static class R49GateException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R49GateException(int httpStatus, String errorCode, String message) {
            this(httpStatus, errorCode, message, false);
        }

        public R49GateException(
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
