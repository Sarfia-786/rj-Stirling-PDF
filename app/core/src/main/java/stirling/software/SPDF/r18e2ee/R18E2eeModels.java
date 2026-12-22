package stirling.software.SPDF.r18e2ee;

import java.time.Instant;
import java.util.List;

/** Immutable domain models for R43-F18 R08 Zero-Knowledge E2EE Sensitive Vault Mode. */
public final class R18E2eeModels {

    private R18E2eeModels() {}

    public record RelationTupleInput(String subjectId, String relation) {}

    public record CreateVaultEnvelopeRequest(
            String vaultName,
            String ciphertextB64,
            String ivB64,
            String aadTag,
            String keyFingerprintSha256,
            List<RelationTupleInput> relationTuples) {}

    public record RotateVaultKeyRequest(
            long expectedVersion,
            String ciphertextB64,
            String ivB64,
            String keyFingerprintSha256) {}

    public record RebacCheckRequest(String subjectId, String requiredPermission) {}

    public record E2eeVaultRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String vaultName,
            String ciphertextB64,
            String ivB64,
            String aadTag,
            String keyFingerprintSha256,
            String ciphertextSha256,
            String chainPrevHash,
            String chainEntryHash,
            List<RelationTupleInput> relationTuples,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record RebacDecisionResult(
            String vaultId,
            String subjectId,
            String requiredPermission,
            boolean allowed,
            String matchedRelation,
            long evaluationMicros) {}

    public record UsageLedgerRecord(
            String usageId,
            String tenantId,
            String principalId,
            String operation,
            String resourceId,
            long serverLatencyMs,
            int statusCode,
            Instant recordedAt) {}
}
