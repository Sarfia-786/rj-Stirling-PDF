package stirling.software.SPDF.r62wcagtag;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Domain models, DTOs, and exceptions for R43-F62 Accessibility Tag Tree Editor (WCAG). */
public final class R62WcagTagModels {

    public static final String FEATURE_ID = "R43-F62";
    public static final String FEATURE_NAME = "Accessibility Tag Tree Editor (WCAG)";

    public static final Set<String> VALID_WCAG_LEVELS =
            Set.of("WCAG_21_AA", "WCAG_21_AAA", "PDF_UA_1", "PDF_UA_2");

    public static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "VALIDATED", "NON_COMPLIANT", "PUBLISHED");

    public static final int MIN_NODE_COUNT = 1;
    public static final int MAX_NODE_COUNT = 50000;

    private R62WcagTagModels() {}

    public record WcagTreeRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String profileName,
            String wcagLevel,
            String documentLang,
            int nodeCount,
            boolean requireAltText,
            String auditHmac,
            String status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record WcagTreeUsageRecord(
            String id,
            String tenantId,
            String treeId,
            String operation,
            String actorId,
            String idempotencyKey,
            int nodeCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CreateWcagTreeRequest(
            String profileName,
            String wcagLevel,
            String documentLang,
            Integer nodeCount,
            Boolean requireAltText,
            String idempotencyKey) {}

    public record UpdateWcagTreeRequest(
            String profileName,
            String wcagLevel,
            String documentLang,
            Integer nodeCount,
            Boolean requireAltText,
            String status,
            Integer expectedVersion) {}

    public record ValidateWcagTreeRequest(
            Boolean altTextPresent,
            Boolean logicalReadingOrder,
            Boolean tableHeadersMarked,
            String documentLang) {}

    public record WcagTreeValidationResponse(
            String treeId,
            String tenantId,
            String wcagLevel,
            String status,
            boolean compliant,
            List<String> findings,
            String auditHmac,
            int version,
            String correlationId,
            Instant evaluatedAt) {}

    public record CreateWcagTreeResult(WcagTreeRecord record, boolean replayed) {}

    public record WcagTreeListResponse(
            String tenantId, int count, List<WcagTreeRecord> items, String correlationId) {}

    public record WcagTreeUsageListResponse(
            String tenantId,
            String treeId,
            int count,
            List<WcagTreeUsageRecord> events,
            String correlationId) {}

    public static class WcagTagException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public WcagTagException(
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
