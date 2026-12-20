package stirling.software.SPDF.r32plugin;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r32plugin.R32PluginModels.CreateManifestResult;
import stirling.software.SPDF.r32plugin.R32PluginModels.CreatePluginManifestRequest;
import stirling.software.SPDF.r32plugin.R32PluginModels.DeleteManifestResult;
import stirling.software.SPDF.r32plugin.R32PluginModels.PluginManifestRecord;
import stirling.software.SPDF.r32plugin.R32PluginModels.R32PluginException;
import stirling.software.SPDF.r32plugin.R32PluginModels.UpdateManifestResult;
import stirling.software.SPDF.r32plugin.R32PluginModels.UpdatePluginManifestRequest;
import stirling.software.SPDF.r32plugin.R32PluginModels.UsageSummary;

/**
 * REST controller for R43-F32 (Sandboxed Plugin & Marketplace Hook Runtime), mounted on both the
 * canonical path and concise alias path with fail-closed tenant authentication.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/sandboxed-plugin-marketplace-hook-runtime",
    "/api/v2/rj_stirling_pdf/plugin-runtime"
})
public class R32PluginController {

    private final PlatformAuthGuard authGuard;
    private final R32PluginService pluginService;

    @Autowired
    public R32PluginController(PlatformAuthGuard authGuard, R32PluginService pluginService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.pluginService =
                Objects.requireNonNull(pluginService, "pluginService must not be null");
    }

    @PostMapping("")
    public ResponseEntity<Object> createManifest(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreatePluginManifestRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateManifestResult result =
                    pluginService.createManifest(principal, idempotencyKey, body);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("manifest", result.manifest());
            payload.put("replayed", result.replayed());
            payload.put("cloudEvent", result.event());

            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            ResponseEntity.BodyBuilder builder =
                    ResponseEntity.status(status)
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Correlation-Id", correlationId)
                            .header("ETag", "\"" + result.manifest().version() + "\"");
            if (result.replayed()) {
                builder.header("X-Idempotent-Replay", "true");
            }
            return builder.body(payload);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    @GetMapping("")
    public ResponseEntity<Object> listManifests(
            HttpServletRequest request,
            @RequestParam(value = "hookEvent", required = false) String hookEvent,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<PluginManifestRecord> items =
                    pluginService.listManifests(principal, hookEvent, enabled, limit);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", items.size());
            payload.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Correlation-Id", correlationId)
                    .body(payload);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Object> getManifest(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            PluginManifestRecord manifest = pluginService.getManifest(principal, id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Correlation-Id", correlationId)
                    .header("ETag", "\"" + manifest.version() + "\"")
                    .body(manifest);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Object> updateManifest(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody UpdatePluginManifestRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            Integer headerVersion = parseIfMatchVersion(ifMatch);
            UpdateManifestResult result =
                    pluginService.updateManifest(principal, id, headerVersion, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("manifest", result.manifest());
            payload.put("cloudEvent", result.event());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Correlation-Id", correlationId)
                    .header("ETag", "\"" + result.manifest().version() + "\"")
                    .body(payload);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Object> deleteManifest(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            DeleteManifestResult result = pluginService.deleteManifest(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", result.id());
            payload.put("deleted", result.deleted());
            payload.put("cloudEvent", result.event());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Correlation-Id", correlationId)
                    .body(payload);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<Object> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "limit", defaultValue = "25") int limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            UsageSummary summary = pluginService.getUsageSummary(principal, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Correlation-Id", correlationId)
                    .body(summary);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Object> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            SseEmitter emitter = pluginService.openEventStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .header("X-Correlation-Id", correlationId)
                    .body(emitter);
        } catch (PlatformAuthException e) {
            return buildAuthError(e, correlationId);
        } catch (R32PluginException e) {
            return buildDomainError(e, correlationId);
        }
    }

    private ResponseEntity<Object> buildAuthError(PlatformAuthException e, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.getErrorCode());
        body.put("message", e.getMessage());
        body.put("retryable", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(HttpStatus.valueOf(e.getHttpStatus()))
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Correlation-Id", correlationId)
                .body(body);
    }

    private ResponseEntity<Object> buildDomainError(R32PluginException e, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.getErrorCode());
        body.put("message", e.getMessage());
        body.put("retryable", e.isRetryable());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(HttpStatus.valueOf(e.getHttpStatus()))
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Correlation-Id", correlationId)
                .body(body);
    }

    private static Integer parseIfMatchVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String cleaned = ifMatch.trim().replace("W/", "").replace("\"", "").trim();
        try {
            return Integer.parseInt(cleaned);
        } catch (NumberFormatException ex) {
            throw new R32PluginException(
                    400, "INVALID_IF_MATCH", "If-Match header must be an integer version", false);
        }
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
