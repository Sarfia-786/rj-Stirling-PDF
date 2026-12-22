package stirling.software.SPDF.r50compress;

import java.time.Instant;
import java.util.Map;

/** Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F50. */
public final class R50CompressModels {

    private R50CompressModels() {}

    public enum CodecProfile {
        MRC_JBIG2_LOSSLESS,
        MRC_JPEG2K_BALANCED,
        JBIG2_SYMBOL_DICT,
        JPEG2K_HIGH_RATIO
    }

    public enum JobStatus {
        QUEUED,
        COMPRESSED,
        VERIFIED,
        FAILED
    }

    public record CreateCompressionJobRequest(
            String documentName,
            String codecProfile,
            Integer targetDpi,
            Integer qualityPct,
            Boolean preserveTextLayer,
            Long sourceBytes,
            String idempotencyKey) {}

    public record UpdateCompressionJobRequest(
            String documentName,
            String codecProfile,
            Integer targetDpi,
            Integer qualityPct,
            Boolean preserveTextLayer,
            Long sourceBytes,
            String status,
            Integer version) {}

    public record CompressionJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String documentName,
            CodecProfile codecProfile,
            int targetDpi,
            int qualityPct,
            boolean preserveTextLayer,
            long sourceBytes,
            String compressionHmac,
            JobStatus status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String jobId,
            String operation,
            String actorId,
            String idempotencyKey,
            long sourceBytes,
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

    public static class R50CompressException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R50CompressException(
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
