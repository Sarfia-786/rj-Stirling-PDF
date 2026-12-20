package stirling.software.SPDF.r68fontflat;

import java.time.Instant;
import java.util.List;

/**
 * Domain models, DTOs, enums, and exception types for R43-F68 (Font Subset, Embed &amp; Outline
 * Flattener).
 */
public final class R68FontFlatModels {

    private R68FontFlatModels() {}

    public enum FlattenStrategy {
        SUBSET_EMBED,
        FULL_EMBED,
        OUTLINE_CURVES
    }

    public enum ProfileStatus {
        DRAFT,
        PROCESSED,
        VERIFIED,
        ARCHIVED
    }

    public record FontFlatProfileRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String profileName,
            FlattenStrategy flattenStrategy,
            int subsetThresholdPct,
            boolean preserveCjkCid,
            boolean stripUnusedGlyphs,
            String fontHmac,
            ProfileStatus status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record FontFlatUsageRecord(
            String id,
            String tenantId,
            String profileId,
            String operation,
            String actorId,
            String idempotencyKey,
            Integer subsetThresholdPct,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CreateProfileRequest(
            String idempotencyKey,
            String profileName,
            FlattenStrategy flattenStrategy,
            Integer subsetThresholdPct,
            Boolean preserveCjkCid,
            Boolean stripUnusedGlyphs) {}

    public record UpdateProfileRequest(
            String profileName,
            FlattenStrategy flattenStrategy,
            Integer subsetThresholdPct,
            Boolean preserveCjkCid,
            Boolean stripUnusedGlyphs,
            ProfileStatus status,
            Long expectedVersion) {}

    public record TransitionRequest(ProfileStatus targetStatus, Long expectedVersion) {}

    public record ProfileListResponse(
            List<FontFlatProfileRecord> items, int count, String correlationId) {}

    public record UsageListResponse(
            String profileId, List<FontFlatUsageRecord> items, int count, String correlationId) {}

    public record OperationResult(
            FontFlatProfileRecord profile, boolean idempotentReplay, String correlationId) {}

    public static class FontFlatException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;

        public FontFlatException(int httpStatus, String errorCode, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }

        public FontFlatException(
                int httpStatus, String errorCode, String message, Throwable cause) {
            super(message, cause);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }

        public int getHttpStatus() {
            return httpStatus;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }
}
