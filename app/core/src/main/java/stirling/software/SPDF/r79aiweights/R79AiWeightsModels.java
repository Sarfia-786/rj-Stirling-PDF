package stirling.software.SPDF.r79aiweights;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;

/** Domain models, DTOs, enums, and domain exceptions for R43-F79 Open-Weight AI Model Research. */
public final class R79AiWeightsModels {

    private R79AiWeightsModels() {}

    public static final Set<String> VALID_TASK_DOMAINS =
            Set.of("OCR", "LAYOUT_PARSE", "REDACTION_NER", "SUMMARIZATION");

    public static final Set<String> VALID_LICENSE_TIERS =
            Set.of("APACHE_2", "MIT", "COMMERCIAL_OPEN", "RESEARCH_ONLY");

    public static final Set<String> VALID_STATUSES =
            Set.of("BENCHMARKING", "APPROVED", "REJECTED", "ARCHIVED");

    public static final int MIN_PARAMETER_COUNT_M = 1;
    public static final int MAX_PARAMETER_COUNT_M = 500_000;

    public static String normalizeEnum(String raw, String fieldName, Set<String> allowed) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException(400, "INVALID_" + fieldName, fieldName + " is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new DomainException(
                    400,
                    "INVALID_" + fieldName,
                    fieldName + " must be one of " + allowed + ", got: " + raw);
        }
        return normalized;
    }

    public record ModelResearchRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String modelName,
            String taskDomain,
            String licenseTier,
            int parameterCountM,
            boolean localQuantized,
            String evalHmac,
            String status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record ModelUsageEvent(
            String id,
            String tenantId,
            String modelId,
            String operation,
            String actorId,
            String idempotencyKey,
            int parameterCountM,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record CreateModelResearchRequest(
            String idempotencyKey,
            String modelName,
            String taskDomain,
            String licenseTier,
            Integer parameterCountM,
            Boolean localQuantized,
            String status) {}

    public record UpdateModelResearchRequest(
            String modelName,
            String taskDomain,
            String licenseTier,
            Integer parameterCountM,
            Boolean localQuantized,
            String status,
            Integer expectedVersion) {}

    public record StatusTransitionRequest(String status, Integer expectedVersion) {}

    public record CreateModelResearchResult(ModelResearchRecord record, boolean idempotentReplay) {}

    public static class DomainException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;

        public DomainException(int httpStatus, String errorCode, String message) {
            super(message);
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
