package stirling.software.SPDF.r34pwa;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Domain models, DTOs, CloudEvents 1.0 envelope, and error types for R43-F34 (Offline-First
 * Responsive PWA & Push Alerts).
 */
public final class R34PwaModels {

    public static final String CLOUD_EVENT_SPEC_VERSION = "1.0";
    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.offline_first_responsive_pwa_push_alerts.v1";
    public static final String CLOUD_EVENT_SOURCE = "/stirling-pdf/r43-f34/pwa-push";

    public static final int MIN_OFFLINE_QUOTA_MB = 10;
    public static final int MAX_OFFLINE_QUOTA_MB = 2048;

    private R34PwaModels() {}

    public enum CacheStrategy {
        CACHE_FIRST,
        NETWORK_FIRST,
        STALE_WHILE_REVALIDATE;

        public static Optional<CacheStrategy> parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            try {
                return Optional.of(CacheStrategy.valueOf(raw.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        }
    }

    public enum SubscriptionStatus {
        ACTIVE,
        PAUSED,
        REVOKED;

        public static Optional<SubscriptionStatus> parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            try {
                return Optional.of(SubscriptionStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        }
    }

    public record CreateSubscriptionRequest(
            String deviceId,
            String endpointUrl,
            String vapidPublicKey,
            String cacheStrategy,
            Integer offlineQuotaMb,
            List<String> alertChannels) {}

    public record UpdateSubscriptionRequest(
            Long expectedVersion,
            String endpointUrl,
            String vapidPublicKey,
            String cacheStrategy,
            Integer offlineQuotaMb,
            List<String> alertChannels,
            String status) {}

    public record PwaSubscriptionRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String deviceId,
            String endpointUrl,
            String vapidKeySha256,
            String cacheStrategy,
            int offlineQuotaMb,
            List<String> alertChannels,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {

        public PwaSubscriptionRecord {
            alertChannels = alertChannels == null ? List.of() : List.copyOf(alertChannels);
        }
    }

    public record CreateSubscriptionResult(PwaSubscriptionRecord subscription, boolean replayed) {}

    public record UsageLedgerEntry(
            String id,
            String tenantId,
            String subscriptionId,
            String operation,
            String actorId,
            String idempotencyKey,
            int offlineQuotaMb,
            int httpStatus,
            String eventType,
            String correlationId,
            Instant createdAt) {}

    public record UsageSummaryResponse(
            String tenantId,
            long totalSubscriptions,
            long activeSubscriptions,
            long totalOfflineQuotaMb,
            long totalOperations,
            Map<String, Long> operationsByType,
            List<UsageLedgerEntry> recentLedger,
            Instant generatedAt) {

        public UsageSummaryResponse {
            operationsByType =
                    operationsByType == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(operationsByType));
            recentLedger = recentLedger == null ? List.of() : List.copyOf(recentLedger);
        }
    }

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            String tenantid,
            String correlationid,
            Map<String, Object> data) {

        public CloudEventEnvelope {
            data = data == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(data));
        }
    }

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
