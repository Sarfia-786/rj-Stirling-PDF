package stirling.software.SPDF.certesign;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class CertEsignModels {

    private CertEsignModels() {}

    public record SignEnvelopeRequest(
            String pdfBase64,
            String signerCn,
            String certPemOrFingerprint,
            Set<String> tags,
            String reason) {}

    public record UpdateEnvelopeStateRequest(
            long expectedVersion, String targetState, String reason) {}

    public record FederatedQueryRequest(
            String queryText, Set<String> allowedTags, Set<String> requiredStates, int limit) {}

    public record CertEsignAuditTransition(
            String id,
            String recordId,
            String tenantId,
            int seqNo,
            String transitionState,
            String prevChecksum,
            String entryChecksum,
            String eventType,
            Instant createdAt) {}

    public record CertEsignRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            String documentSha256,
            String signerCn,
            String certFingerprintSha256,
            String signatureHex,
            String signatureAlgorithm,
            Set<String> tags,
            String auditChecksum,
            boolean degradedFallbackUsed,
            long latencyMs,
            Instant createdAt,
            Instant updatedAt,
            List<CertEsignAuditTransition> auditTrail) {}

    public record RankedEnvelopeHit(CertEsignRecord record, double rrfScore) {}

    public record CertEsignTenantUsage(
            String tenantId,
            long totalEnvelopesSigned,
            long totalVerifications,
            long totalFederatedQueries,
            boolean degradedModeActive) {}
}
