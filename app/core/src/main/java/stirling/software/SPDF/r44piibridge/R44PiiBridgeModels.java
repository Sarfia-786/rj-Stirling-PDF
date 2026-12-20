package stirling.software.SPDF.r44piibridge;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/** Domain models, DTOs, and error types for R43-F44 Neural PII-to-Redaction Bridge. */
public final class R44PiiBridgeModels {

    private R44PiiBridgeModels() {}

    public enum DetectorProfile {
        HIPAA_SAFE_HARBOR,
        GDPR_PII,
        PCI_DSS,
        CUSTOM;

        public static DetectorProfile parseStrict(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new BridgeException(
                        400, "INVALID_DETECTOR_PROFILE", "detectorProfile is required", false);
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (DetectorProfile profile : values()) {
                if (profile.name().equals(normalized)) {
                    return profile;
                }
            }
            throw new BridgeException(
                    400, "INVALID_DETECTOR_PROFILE", "Unsupported detectorProfile: " + raw, false);
        }
    }

    public enum BridgeStatus {
        ACTIVE,
        PAUSED,
        COMPLETED;

        public static BridgeStatus parseStrict(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new BridgeException(400, "INVALID_STATUS", "status is required", false);
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (BridgeStatus status : values()) {
                if (status.name().equals(normalized)) {
                    return status;
                }
            }
            throw new BridgeException(
                    400, "INVALID_STATUS", "Unsupported bridge status: " + raw, false);
        }
    }

    public record CreateBridgeRequest(
            String sourceOcrJobId,
            String detectorProfile,
            Integer confidenceThresholdPct,
            List<String> entityTypes,
            Boolean autoRasterize,
            String idempotencyKey) {}

    public record UpdateBridgeRequest(
            String detectorProfile,
            Integer confidenceThresholdPct,
            List<String> entityTypes,
            Boolean autoRasterize,
            String status,
            Integer expectedVersion) {}

    public record BridgeRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String sourceOcrJobId,
            DetectorProfile detectorProfile,
            int confidenceThresholdPct,
            List<String> entityTypes,
            boolean autoRasterize,
            String auditHmac,
            BridgeStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateBridgeResult(BridgeRecord bridge, boolean replayed, int httpStatus) {}

    public record UsageLedgerEntry(
            String id,
            String tenantId,
            String bridgeId,
            String operation,
            String actorId,
            String idempotencyKey,
            Integer confidenceThresholdPct,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            String tenantid,
            String correlationid,
            Object data) {}

    public static class BridgeException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public BridgeException(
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
