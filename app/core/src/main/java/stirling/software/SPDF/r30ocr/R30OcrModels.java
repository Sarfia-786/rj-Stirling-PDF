package stirling.software.SPDF.r30ocr;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models and canonical exception type for R43-F30 (R34 Neural OCR &amp; R43
 * Attachment Ingestion).
 */
public final class R30OcrModels {

    private R30OcrModels() {}

    public record CreateOcrJobRequest(
            String filename,
            String mimeType,
            Long sizeBytes,
            String languageCode,
            String contentBase64,
            String rawText,
            Integer maxChunkChars) {}

    public record UpdateOcrJobRequest(
            Long expectedVersion,
            String status,
            String languageCode,
            String extractedText,
            Boolean quarantined) {}

    public record OcrChunkRecord(
            String id,
            String jobId,
            String tenantId,
            int chunkIndex,
            String content,
            int tokenEstimate,
            int charOffsetStart,
            int charOffsetEnd,
            Instant createdAt) {}

    public record OcrJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String filename,
            String mimeType,
            long sizeBytes,
            String languageCode,
            String extractedText,
            double confidenceScore,
            String attachmentSha256,
            boolean quarantined,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt,
            List<OcrChunkRecord> chunks) {

        public OcrJobRecord {
            chunks = chunks == null ? List.of() : List.copyOf(chunks);
        }
    }

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String jobId,
            String action,
            String mimeType,
            long sizeBytes,
            int chunkCount,
            boolean quarantined,
            String actorId,
            Instant recordedAt) {}

    public record CreateOcrOutcome(OcrJobRecord job, boolean replayed) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {

        public CloudEventEnvelope {
            data = data == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(data));
        }
    }

    /** Domain exception carrying HTTP status, canonical error code, and retryability flag. */
    public static final class R30OcrException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R30OcrException(int httpStatus, String errorCode, String message) {
            this(httpStatus, errorCode, message, false);
        }

        public R30OcrException(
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
