package stirling.software.SPDF.r16sdk;

import java.time.Instant;
import java.util.List;

/** Immutable domain models for R43-F16 Frozen v1.0 OpenAPI/gRPC & Typed Client SDKs. */
public final class R16SdkModels {

    private R16SdkModels() {}

    public record CreateSdkGrantRequest(
            String clientName,
            String sdkLanguage,
            String apiVersion,
            List<String> scopes,
            int ttlDays) {}

    public record RevokeSdkGrantRequest(long expectedVersion, String reason) {}

    public record VerifyGrantKeyRequest(String rawGrantKey) {}

    public record SdkApiKeyGrantRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String clientName,
            String sdkLanguage,
            String apiVersion,
            String contractSha256,
            String grantKeyHashSha256,
            List<String> scopes,
            String status,
            String revokeReason,
            Instant expiresAt,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record SdkGrantIssuanceResult(
            SdkApiKeyGrantRecord grant, String issuedGrantKeyOnce, boolean created) {}

    public record GrantAuditEventRecord(
            String eventId,
            String grantId,
            String tenantId,
            String action,
            String actorId,
            String detail,
            Instant recordedAt) {}

    public record FrozenContractDescriptor(
            String apiVersion,
            String openApiVersion,
            String grpcProtoPackage,
            List<String> supportedLanguages,
            String contractSha256) {}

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
