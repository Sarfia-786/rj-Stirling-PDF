package stirling.software.SPDF.r27sso;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable domain models, DTOs, CloudEvents 1.0 envelope, and domain exception for R43-F27 (SSO
 * SAML/OIDC, SCIM 2.0 Provisioning & Immutable Hash-Chained Audit Log).
 */
public final class R27SsoModels {

    private R27SsoModels() {}

    public record CreateSsoConnectionRequest(
            String providerType,
            String issuerUrl,
            String clientId,
            Boolean scimEnabled,
            Map<String, String> roleMapping) {

        public CreateSsoConnectionRequest {
            roleMapping = copyStringMap(roleMapping);
        }
    }

    public record UpdateSsoConnectionRequest(
            String issuerUrl,
            String clientId,
            Boolean scimEnabled,
            Map<String, String> roleMapping,
            String status,
            Long expectedVersion) {

        public UpdateSsoConnectionRequest {
            roleMapping = roleMapping == null ? null : copyStringMap(roleMapping);
        }
    }

    public record ScimProvisionRequest(
            String externalId, String email, String displayName, String role, Boolean active) {}

    public record ScimUserRecord(
            String id,
            String tenantId,
            String connectionId,
            String externalId,
            String email,
            String displayName,
            String role,
            boolean active,
            Instant provisionedAt) {}

    public record SsoConnectionRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String providerType,
            String issuerUrl,
            String clientId,
            boolean scimEnabled,
            Map<String, String> roleMapping,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {

        public SsoConnectionRecord {
            roleMapping = copyStringMap(roleMapping);
        }
    }

    public record ImmutableAuditEntry(
            String id,
            String tenantId,
            long sequenceNum,
            String connectionId,
            String action,
            String actor,
            String detailsJson,
            String prevHash,
            String entryHash,
            Instant createdAt) {}

    public record AuditChainVerification(
            String tenantId,
            boolean valid,
            int entryCount,
            String headHash,
            String failureReason) {}

    public record CreateSsoOutcome(SsoConnectionRecord record, boolean replayed) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {

        public CloudEventEnvelope {
            data = data == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(data));
        }
    }

    public static final class R27SsoException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R27SsoException(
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

    private static Map<String, String> copyStringMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
