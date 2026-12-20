package stirling.software.SPDF.r31helm;

import java.time.Instant;
import java.util.Map;

public final class R31HelmModels {

    private R31HelmModels() {}

    public record CreateHelmBundleRequest(
            String releaseName,
            String chartVersion,
            String imageDigest,
            Boolean airGapped,
            String registryMirror) {}

    public record UpdateHelmBundleRequest(Long expectedVersion, String status) {}

    public record HelmBundleRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String releaseName,
            String chartVersion,
            String imageDigest,
            boolean airGapped,
            String registryMirror,
            String bundleSha256,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String ledgerId,
            String tenantId,
            String bundleId,
            String action,
            int units,
            String actor,
            Instant recordedAt) {}

    public record CreateHelmOutcome(HelmBundleRecord record, boolean replay) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String tenantid,
            String time,
            Map<String, Object> data) {}
}
