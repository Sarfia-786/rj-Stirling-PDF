package stirling.software.SPDF.r77stampqr;

import java.time.Instant;
import java.util.List;

/** Immutable domain models and API exception for R43-F77 (Custom Stamp, QR & Seal Library). */
public final class R77StampQrModels {

    private R77StampQrModels() {}

    public record StampQrAssetRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String assetName,
            String assetType,
            String payloadTemplate,
            int opacityPercent,
            boolean includeTimestamp,
            String sealHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateStampQrAssetRequest(
            String id,
            String assetName,
            String assetType,
            String payloadTemplate,
            Integer opacityPercent,
            Boolean includeTimestamp,
            String status) {}

    public record UpdateStampQrAssetRequest(
            Long expectedVersion,
            String assetName,
            String payloadTemplate,
            Integer opacityPercent,
            Boolean includeTimestamp,
            String status) {}

    public record CreateStampQrAssetResult(StampQrAssetRecord record, boolean replayed) {}

    public record VerifySealRequest(String sealHmac) {}

    public record VerifySealResponse(
            String assetId,
            String tenantId,
            boolean valid,
            String computedSealHmac,
            String expectedSealHmac,
            Instant verifiedAt) {}

    public record UsageEventRecord(
            String id,
            String tenantId,
            String assetId,
            String operation,
            String actorId,
            String idempotencyKey,
            int opacityPercent,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            double averageOpacityPercent,
            List<UsageEventRecord> recentEvents) {}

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
