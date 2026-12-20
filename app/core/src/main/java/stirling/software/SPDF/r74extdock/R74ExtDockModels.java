package stirling.software.SPDF.r74extdock;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models for R43-F74 (Chrome/Edge Extension Quick-PDF Dock). */
public final class R74ExtDockModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE =
            "urn:rj-stirling-pdf:r43-f74:extension-quick-dock";
    public static final String CLOUDEVENT_TYPE =
            "stirling.pdf.r43.f74.extension_quick_dock.changed";

    private R74ExtDockModels() {}

    public record ExtDockRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String dockName,
            String browserTarget,
            String defaultAction,
            int maxTabBatch,
            boolean requireDomainAllowlist,
            String dockHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateExtDockRequest(
            String idempotencyKey,
            String dockName,
            String browserTarget,
            String defaultAction,
            Integer maxTabBatch,
            Boolean requireDomainAllowlist,
            String status) {}

    public record UpdateExtDockRequest(
            Long expectedVersion,
            String dockName,
            String browserTarget,
            String defaultAction,
            Integer maxTabBatch,
            Boolean requireDomainAllowlist,
            String status) {}

    public record CreateExtDockResult(
            ExtDockRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String dockId,
            String operation,
            String actorId,
            String idempotencyKey,
            int maxTabBatch,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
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
