package stirling.software.SPDF.r33i18n;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Domain models, request/response records, CloudEvents 1.0 envelope, and typed exceptions for
 * R43-F33 (Full i18n, RTL &amp; Regional Compliance Pack).
 */
public final class R33I18nModels {

    public static final String CLOUDEVENT_SPEC_VERSION = "1.0";
    public static final String CLOUDEVENT_TYPE =
            "com.signet.r43.full_i18n_rtl_regional_compliance_pack.v1";
    public static final String CLOUDEVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/full-i18n-rtl-regional-compliance-pack";

    public static final int MIN_RETENTION_DAYS = 30;
    public static final int MAX_RETENTION_DAYS = 3650;

    public static final Set<String> RTL_LANGUAGE_PREFIXES = Set.of("ar", "he", "fa", "ur");

    public static final Set<String> SUPPORTED_REGIMES =
            Set.of("GDPR", "HIPAA", "DPDP_IN", "SOC2", "CCPA", "ISO27001");

    public static final Set<String> ALLOWED_PACK_STATUSES = Set.of("ACTIVE", "DRAFT", "ARCHIVED");

    private R33I18nModels() {}

    public enum TextDirection {
        LTR,
        RTL
    }

    public enum ComplianceRegime {
        GDPR,
        HIPAA,
        DPDP_IN,
        SOC2,
        CCPA,
        ISO27001;

        public static ComplianceRegime parseStrict(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new R33ValidationException(
                        "INVALID_COMPLIANCE_REGIME", "complianceRegime is required");
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (ComplianceRegime regime : values()) {
                if (regime.name().equals(normalized)) {
                    return regime;
                }
            }
            throw new R33ValidationException(
                    "INVALID_COMPLIANCE_REGIME",
                    "Unsupported complianceRegime '"
                            + raw
                            + "'; allowed values: "
                            + SUPPORTED_REGIMES);
        }
    }

    public record CreatePackRequest(
            String idempotencyKey,
            String locale,
            String complianceRegime,
            String residencyRegion,
            Integer retentionDays,
            String bundleContent,
            String bundleSha256,
            String status) {}

    public record UpdatePackRequest(
            Long expectedVersion,
            String locale,
            String complianceRegime,
            String residencyRegion,
            Integer retentionDays,
            String bundleContent,
            String bundleSha256,
            String status) {}

    public record I18nCompliancePack(
            String id,
            String tenantId,
            String idempotencyKey,
            String locale,
            String direction,
            String complianceRegime,
            String residencyRegion,
            int retentionDays,
            String bundleSha256,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {}

    public record CreatePackResult(
            I18nCompliancePack pack, boolean replayed, CloudEventEnvelope event) {}

    public record UpdatePackResult(I18nCompliancePack pack, CloudEventEnvelope event) {}

    public record DeletePackResult(
            String id, String status, boolean deleted, CloudEventEnvelope event) {}

    public record UsageEntry(
            String id,
            String tenantId,
            String packId,
            String operation,
            String actorId,
            String locale,
            String complianceRegime,
            int units,
            String eventId,
            Instant createdAt) {}

    public record UsageSummary(
            String tenantId,
            long totalOperations,
            long totalUnits,
            Map<String, Long> byOperation,
            Map<String, Long> byRegime,
            List<UsageEntry> recentEntries) {}

    public static class R33DomainException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R33DomainException(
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

    public static final class R33ValidationException extends R33DomainException {
        public R33ValidationException(String errorCode, String message) {
            super(400, errorCode, message, false);
        }
    }

    public static final class R33NotFoundException extends R33DomainException {
        public R33NotFoundException(String message) {
            super(404, "PACK_NOT_FOUND", message, false);
        }
    }

    public static final class R33ConflictException extends R33DomainException {
        public R33ConflictException(String errorCode, String message) {
            super(409, errorCode, message, false);
        }
    }

    public static final class R33RateLimitException extends R33DomainException {
        private final long retryAfterSeconds;

        public R33RateLimitException(String message, long retryAfterSeconds) {
            super(429, "RATE_LIMIT_EXCEEDED", message, true);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
