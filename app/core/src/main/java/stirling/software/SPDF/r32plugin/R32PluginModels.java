package stirling.software.SPDF.r32plugin;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Domain models, constants, CloudEvents 1.0 envelope, and error types for R43-F32 (Sandboxed Plugin
 * & Marketplace Hook Runtime).
 */
public final class R32PluginModels {

    public static final String CLOUD_EVENT_SPEC_VERSION = "1.0";
    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.sandboxed_plugin_marketplace_hook_runtime.v1";
    public static final String CLOUD_EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/sandboxed-plugin-marketplace-hook-runtime";

    public static final Set<String> ALLOWED_PERMISSIONS =
            Set.of("pdf.read", "pdf.write", "ocr.run", "webhook.emit");

    public static final int MIN_SANDBOX_MEMORY_MB = 16;
    public static final int MAX_SANDBOX_MEMORY_MB = 512;
    public static final int DEFAULT_SANDBOX_MEMORY_MB = 128;

    public static final int MIN_SANDBOX_TIMEOUT_MS = 100;
    public static final int MAX_SANDBOX_TIMEOUT_MS = 30_000;
    public static final int DEFAULT_SANDBOX_TIMEOUT_MS = 5_000;

    private R32PluginModels() {}

    public record CreatePluginManifestRequest(
            String idempotencyKey,
            String pluginSlug,
            String pluginVersion,
            String hookEvent,
            List<String> permissions,
            String signatureSha256,
            Integer sandboxMemoryMb,
            Integer sandboxTimeoutMs,
            Boolean enabled) {}

    public record UpdatePluginManifestRequest(
            String pluginVersion,
            String hookEvent,
            List<String> permissions,
            String signatureSha256,
            Integer sandboxMemoryMb,
            Integer sandboxTimeoutMs,
            Boolean enabled,
            String status,
            Integer version) {}

    public record PluginManifestRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String pluginSlug,
            String pluginVersion,
            String hookEvent,
            List<String> permissions,
            String signatureSha256,
            int sandboxMemoryMb,
            int sandboxTimeoutMs,
            boolean enabled,
            String status,
            String payloadSha256,
            int version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record PluginUsageRecord(
            String id,
            String tenantId,
            String manifestId,
            String operation,
            String actorId,
            int units,
            int statusCode,
            String eventType,
            String correlationId,
            Instant recordedAt) {}

    public record UsageSummary(
            String tenantId,
            long totalEvents,
            long totalUnits,
            Map<String, Long> operationsByType,
            List<PluginUsageRecord> recentEntries) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            String time,
            String datacontenttype,
            Map<String, Object> data) {}

    public record CreateManifestResult(
            PluginManifestRecord manifest, boolean replayed, CloudEventEnvelope event) {}

    public record UpdateManifestResult(PluginManifestRecord manifest, CloudEventEnvelope event) {}

    public record DeleteManifestResult(String id, boolean deleted, CloudEventEnvelope event) {}

    public static class R32PluginException extends RuntimeException {

        private final int httpStatus;
        private final String errorCode;
        private final boolean retryable;

        public R32PluginException(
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
