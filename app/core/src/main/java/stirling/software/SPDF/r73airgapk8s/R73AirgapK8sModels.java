package stirling.software.SPDF.r73airgapk8s;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Data models and exception types for R43-F73 (Sovereign Air-Gapped K8s Helm Suite). */
public final class R73AirgapK8sModels {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_RENDERED = "RENDERED";
    public static final String STATUS_VERIFIED = "VERIFIED";
    public static final String STATUS_DEPLOYED = "DEPLOYED";

    public static final Set<String> VALID_STATUSES =
            Set.of(STATUS_DRAFT, STATUS_RENDERED, STATUS_VERIFIED, STATUS_DEPLOYED);

    public static final int MIN_REPLICAS = 1;
    public static final int MAX_REPLICAS = 100;

    private R73AirgapK8sModels() {}

    /** Request payload to create a new air-gapped K8s Helm release definition. */
    public record CreateHelmReleaseRequest(
            String releaseName,
            String k8sNamespace,
            String registryMirrorUri,
            Integer replicaCount,
            Boolean fipsStrictMode,
            Boolean egressDenyAll,
            String status) {}

    /** Request payload to update an existing air-gapped K8s Helm release definition. */
    public record UpdateHelmReleaseRequest(
            String releaseName,
            String k8sNamespace,
            String registryMirrorUri,
            Integer replicaCount,
            Boolean fipsStrictMode,
            Boolean egressDenyAll,
            String status,
            Long expectedVersion) {}

    /** Persisted record representing an air-gapped K8s Helm release definition. */
    public record HelmReleaseRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String releaseName,
            String k8sNamespace,
            String registryMirrorUri,
            int replicaCount,
            boolean fipsStrictMode,
            boolean egressDenyAll,
            String manifestHmac,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    /** Result wrapper indicating whether creation was newly persisted or replayed idempotently. */
    public record CreateHelmReleaseResult(HelmReleaseRecord record, boolean replayed) {}

    /** Persisted audit/usage event linked to an air-gapped K8s Helm release. */
    public record UsageEventRecord(
            String id,
            String tenantId,
            String releaseId,
            String operation,
            String actorId,
            String idempotencyKey,
            int replicaCount,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    /** Aggregated usage summary returned by GET /usage. */
    public record UsageSummaryResponse(
            String tenantId,
            long totalOperations,
            long totalReplicasRequested,
            List<UsageEventRecord> events) {}

    /** Structured domain/API exception mapped directly to HTTP responses. */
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
