package stirling.software.SPDF.r24export;

import java.time.Instant;
import java.util.Map;

/**
 * Immutable domain models and request/response records for R43-F24 (Deterministic PDF & Branded
 * Report Export).
 */
public final class R24ExportModels {

    private R24ExportModels() {}

    public record CreateExportJobRequest(
            String idempotencyKey,
            String templateName,
            String exportFormat,
            String brandProfile,
            String pdfaProfile,
            Map<String, Object> astPayload,
            Integer pageCount) {}

    public record UpdateExportStatusRequest(
            String jobStatus,
            Long expectedVersion,
            Integer pageCount,
            Long renderLatencyMs,
            Boolean degradedMode,
            String failureReason) {}

    public record ExportJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String templateName,
            String exportFormat,
            String brandProfile,
            String astJson,
            String renderedHtml,
            String renderedHtmlSha256,
            String pdfaProfile,
            String jobStatus,
            int pageCount,
            long renderLatencyMs,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record ExportEventRecord(
            String id,
            String jobId,
            String tenantId,
            String eventType,
            String eventSource,
            String specVersion,
            String fromStatus,
            String toStatus,
            String actorId,
            String correlationId,
            String payloadJson,
            Instant createdAt) {}

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String jobId,
            String operationType,
            String exportFormat,
            int pageCount,
            long renderLatencyMs,
            boolean degradedMode,
            String actorId,
            Instant recordedAt) {}

    public record CreateJobOutcome(ExportJobRecord job, boolean replayed) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {}
}
