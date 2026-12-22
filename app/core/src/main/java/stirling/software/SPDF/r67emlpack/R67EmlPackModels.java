package stirling.software.SPDF.r67emlpack;

import java.time.Instant;
import java.util.Set;

/** Immutable domain records and request/response DTOs for R43-F67 EML Packs. */
public final class R67EmlPackModels {

    public static final String TABLE_PACKS = "rj_stirling_pdf_eml_packs_f67";
    public static final String TABLE_USAGE = "rj_stirling_pdf_eml_pack_usage_f67";

    public static final Set<String> VALID_SOURCE_FORMATS =
            Set.of("EML", "MSG", "MBOX", "MIME_BUNDLE");
    public static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "PACKAGED", "SEALED", "ARCHIVED");

    public static final int MIN_ATTACHMENT_COUNT = 0;
    public static final int MAX_ATTACHMENT_COUNT = 500;

    private R67EmlPackModels() {}

    public record EmlPackRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String packName,
            String sourceFormat,
            int attachmentCount,
            boolean embedAttachmentsAsPdfa3,
            boolean stripTrackingPixels,
            String packHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record EmlPackUsageRecord(
            String id,
            String tenantId,
            String packId,
            String operation,
            String actorId,
            String idempotencyKey,
            int attachmentCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CreateEmlPackRequest(
            String idempotencyKey,
            String packName,
            String sourceFormat,
            Integer attachmentCount,
            Boolean embedAttachmentsAsPdfa3,
            Boolean stripTrackingPixels,
            String rawPayload) {}

    public record UpdateEmlPackRequest(
            String packName,
            String sourceFormat,
            Integer attachmentCount,
            Boolean embedAttachmentsAsPdfa3,
            Boolean stripTrackingPixels,
            String status,
            Long expectedVersion) {}

    public static final class EmlPackException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;

        public EmlPackException(int httpStatus, String errorCode, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }

        public EmlPackException(int httpStatus, String errorCode, String message, Throwable cause) {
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
