package stirling.software.SPDF.r54preflight;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Domain models, enums, request/response records, and exception types for R43-F54 Booklet, N-Up,
 * Crop & Print Preflight.
 */
public final class R54PreflightModels {

    private R54PreflightModels() {}

    public static final int MIN_BLEED_MM = 0;
    public static final int MAX_BLEED_MM = 25;
    public static final int MIN_IMAGE_DPI = 150;
    public static final int MAX_IMAGE_DPI = 600;
    public static final int MAX_JOB_NAME_LENGTH = 255;
    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    public static final Set<String> VALID_IMPOSITION_MODES =
            Set.of("BOOKLET_SADDLE", "NUP_2X1", "NUP_2X2", "CROP_BLEED");

    public static final Set<String> VALID_COLOR_SPACES =
            Set.of("CMYK_PDFX4", "CMYK_PDFX1A", "GRAYSCALE", "SRGB");

    public static final Set<String> VALID_STATUSES = Set.of("READY", "PASSED", "FAILED");

    public enum ImpositionMode {
        BOOKLET_SADDLE,
        NUP_2X1,
        NUP_2X2,
        CROP_BLEED;

        public static ImpositionMode parse(String value) {
            if (value == null || value.isBlank()) {
                throw new PreflightApiException(
                        400, "INVALID_IMPOSITION_MODE", "impositionMode is required", false);
            }
            String normalized = value.trim().toUpperCase(Locale.ROOT);
            try {
                return ImpositionMode.valueOf(normalized);
            } catch (IllegalArgumentException ex) {
                throw new PreflightApiException(
                        400,
                        "INVALID_IMPOSITION_MODE",
                        "impositionMode must be one of BOOKLET_SADDLE, NUP_2X1, NUP_2X2, CROP_BLEED",
                        false);
            }
        }
    }

    public enum ColorSpace {
        CMYK_PDFX4,
        CMYK_PDFX1A,
        GRAYSCALE,
        SRGB;

        public static ColorSpace parse(String value) {
            if (value == null || value.isBlank()) {
                throw new PreflightApiException(
                        400, "INVALID_COLOR_SPACE", "colorSpace is required", false);
            }
            String normalized = value.trim().toUpperCase(Locale.ROOT);
            try {
                return ColorSpace.valueOf(normalized);
            } catch (IllegalArgumentException ex) {
                throw new PreflightApiException(
                        400,
                        "INVALID_COLOR_SPACE",
                        "colorSpace must be one of CMYK_PDFX4, CMYK_PDFX1A, GRAYSCALE, SRGB",
                        false);
            }
        }
    }

    public enum PreflightStatus {
        READY,
        PASSED,
        FAILED;

        public static PreflightStatus parse(String value) {
            if (value == null || value.isBlank()) {
                throw new PreflightApiException(400, "INVALID_STATUS", "status is required", false);
            }
            String normalized = value.trim().toUpperCase(Locale.ROOT);
            try {
                return PreflightStatus.valueOf(normalized);
            } catch (IllegalArgumentException ex) {
                throw new PreflightApiException(
                        400,
                        "INVALID_STATUS",
                        "status must be one of READY, PASSED, FAILED",
                        false);
            }
        }
    }

    public record CreatePreflightRequest(
            String idempotencyKey,
            String jobName,
            String impositionMode,
            Integer bleedMm,
            String colorSpace,
            Integer minImageDpi) {}

    public record UpdatePreflightRequest(
            String jobName,
            String impositionMode,
            Integer bleedMm,
            String colorSpace,
            Integer minImageDpi,
            String status,
            Long expectedVersion) {}

    public record EvaluatePreflightRequest(
            String idempotencyKey,
            Integer detectedMinDpi,
            Boolean fontsEmbedded,
            Boolean bleedVerified,
            Boolean transparencyFlattened) {}

    public record PreflightRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String jobName,
            String impositionMode,
            int bleedMm,
            String colorSpace,
            int minImageDpi,
            String preflightHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record PreflightUsageRecord(
            String id,
            String tenantId,
            String preflightId,
            String operation,
            String actorId,
            String idempotencyKey,
            int minImageDpi,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record PreflightCreateResult(PreflightRecord record, boolean idempotentReplay) {}

    public record PreflightEvaluationResult(
            PreflightRecord record, boolean passed, List<String> findings) {}

    public static class PreflightApiException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public PreflightApiException(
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
