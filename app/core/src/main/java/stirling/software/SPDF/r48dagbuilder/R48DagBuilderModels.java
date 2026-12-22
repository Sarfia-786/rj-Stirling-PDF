package stirling.software.SPDF.r48dagbuilder;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Immutable domain models and error types for R43-F48 (Visual PDF Pipeline DAG Builder). */
public final class R48DagBuilderModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f48:pipeline-dag";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f48.pipeline_dag.changed";

    private R48DagBuilderModels() {}

    public record PipelineEdge(String fromStep, String toStep) {}

    public record PipelineDagRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String pipelineName,
            String executionMode,
            int maxConcurrency,
            List<String> stepNodes,
            List<PipelineEdge> stepEdges,
            List<String> topologicalOrder,
            String manifestHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreatePipelineDagRequest(
            String idempotencyKey,
            String pipelineName,
            String executionMode,
            Integer maxConcurrency,
            List<String> stepNodes,
            List<PipelineEdge> stepEdges,
            String status) {}

    public record UpdatePipelineDagRequest(
            Long expectedVersion,
            String pipelineName,
            String executionMode,
            Integer maxConcurrency,
            List<String> stepNodes,
            List<PipelineEdge> stepEdges,
            String status) {}

    public record CreatePipelineDagResult(
            PipelineDagRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String dagId,
            String operation,
            String actorId,
            String idempotencyKey,
            int stepCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long totalStepsProcessed,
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
