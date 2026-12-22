package stirling.software.SPDF.pdfa3;

import java.time.Instant;
import java.util.List;

/** Immutable domain models and exception types for the PDF/A-3 Archival & Compliance Validator. */
public final class PdfA3ValidatorModels {

    private PdfA3ValidatorModels() {}

    public record ComplianceFinding(
            String ruleId, String severity, String message, String sourceSpan) {

        public ComplianceFinding {
            if (ruleId == null || ruleId.isBlank()) {
                throw new IllegalArgumentException("ruleId must not be blank");
            }
            if (severity == null || severity.isBlank()) {
                throw new IllegalArgumentException("severity must not be blank");
            }
            if (message == null || message.isBlank()) {
                throw new IllegalArgumentException("message must not be blank");
            }
            if (sourceSpan == null || sourceSpan.isBlank()) {
                throw new IllegalArgumentException("sourceSpan must not be blank");
            }
        }
    }

    public record WebhookConfig(String url, String secret) {}

    public record ValidatePdfA3Request(
            String idempotencyKey,
            String conformanceLevel,
            String pdfBase64,
            String filename,
            WebhookConfig webhook) {}

    public record AcknowledgeRequest(Long expectedVersion, String note) {}

    public record DegradedModeRequest(boolean enabled) {}

    public record ValidationRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String conformanceLevel,
            boolean compliant,
            double confidenceScore,
            List<ComplianceFinding> findings,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant createdAt,
            Instant updatedAt,
            String webhookSignature,
            String eventType) {

        public ValidationRecord {
            findings = findings == null ? List.of() : List.copyOf(findings);
        }
    }

    public record ValidationAuditEntry(
            String auditId,
            String validationId,
            String tenantId,
            long sequenceNum,
            String eventType,
            String actorId,
            String previousChecksum,
            String entryChecksum,
            String detailsJson,
            Instant createdAt) {}

    public record TenantUsageSnapshot(
            String tenantId,
            long totalValidations,
            long compliantCount,
            long nonCompliantCount,
            long degradedCount,
            long acknowledgedCount,
            long deletedCount,
            long totalBytesProcessed,
            boolean degradedModeEnabled) {}

    public static final class ConflictException extends RuntimeException {

        private final String errorCode;

        public ConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class NotFoundException extends RuntimeException {

        private final String errorCode;

        public NotFoundException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }
}
