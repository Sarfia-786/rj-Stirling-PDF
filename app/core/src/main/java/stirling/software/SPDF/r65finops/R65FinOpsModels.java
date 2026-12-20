package stirling.software.SPDF.r65finops;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F65 (R07 Usage Metering & FinOps Telemetry). */
public final class R65FinOpsModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f65:finops-telemetry";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f65.finops_meter.changed";

    private R65FinOpsModels() {}

    public record FinOpsMeterRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String budgetName,
            String costCenter,
            String meterDimension,
            long monthlyQuotaUnits,
            int alertThresholdPct,
            String telemetryHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateFinOpsMeterRequest(
            String idempotencyKey,
            String budgetName,
            String costCenter,
            String meterDimension,
            Long monthlyQuotaUnits,
            Integer alertThresholdPct,
            String status) {}

    public record UpdateFinOpsMeterRequest(
            Long expectedVersion,
            String budgetName,
            Long monthlyQuotaUnits,
            Integer alertThresholdPct,
            String status) {}

    public record CreateFinOpsMeterResult(
            FinOpsMeterRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String meterId,
            String operation,
            String actorId,
            String idempotencyKey,
            long monthlyQuotaUnits,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long totalQuotaUnitsConfigured,
            List<UsageEntry> recentEntries) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            String tenantid,
            Map<String, Object> data) {}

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
