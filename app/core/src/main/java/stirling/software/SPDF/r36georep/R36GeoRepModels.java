package stirling.software.SPDF.r36georep;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models and error types for R43-F36 (Active-Active Multi-Region Geo-Replication).
 */
public final class R36GeoRepModels {

    public static final String CLOUDEVENT_SPECVERSION = "1.0";
    public static final String CLOUDEVENT_SOURCE = "urn:rj-stirling-pdf:r43-f36:geo-replication";
    public static final String CLOUDEVENT_TYPE = "stirling.pdf.r43.f36.geo_replication.changed";

    private R36GeoRepModels() {}

    public record DagEdge(String fromRegion, String toRegion) {}

    public record GeoReplicationRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String topologyName,
            String primaryRegion,
            List<String> replicaRegions,
            List<DagEdge> dagEdges,
            String conflictResolution,
            int rpoSeconds,
            String checkpointHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateGeoRepRequest(
            String idempotencyKey,
            String topologyName,
            String primaryRegion,
            List<String> replicaRegions,
            List<DagEdge> dagEdges,
            String conflictResolution,
            Integer rpoSeconds,
            String status) {}

    public record UpdateGeoRepRequest(
            Long expectedVersion,
            String topologyName,
            List<String> replicaRegions,
            List<DagEdge> dagEdges,
            String conflictResolution,
            Integer rpoSeconds,
            String status) {}

    public record CreateGeoRepResult(
            GeoReplicationRecord record, boolean replayed, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String replicationId,
            String operation,
            String actorId,
            String idempotencyKey,
            int rpoSeconds,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            Map<String, Long> operationsByType,
            long averageRpoSeconds,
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
