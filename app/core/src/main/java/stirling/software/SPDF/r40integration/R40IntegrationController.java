package stirling.software.SPDF.r40integration;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
import stirling.software.SPDF.r40integration.R40IntegrationModels.ApiErrorException;
import stirling.software.SPDF.r40integration.R40IntegrationModels.CreateIntegrationRequest;
import stirling.software.SPDF.r40integration.R40IntegrationModels.CreateIntegrationResult;
import stirling.software.SPDF.r40integration.R40IntegrationModels.PlatformIntegrationRecord;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UpdateIntegrationRequest;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UsageSummaryResponse;

/** REST + SSE controller for R43-F40 (Final Platform Integration). */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/final-platform-integration",
    "/api/v2/rj_stirling_pdf/platform-integration"
})
public class R40IntegrationController {

    private final R40IntegrationService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R40IntegrationController(R40IntegrationService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createManifest(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateIntegrationRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateIntegrationResult result =
                    service.createManifest(principal, idempotencyKey, body);
            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + result.record().version() + "\"")
                    .header("X-Idempotency-Replayed", Boolean.toString(result.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.record());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId(request));
        } catch (ApiErrorException ex) {
            return apiError(ex, request);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listManifests(
            HttpServletRequest request,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<PlatformIntegrationRecord> items =
                    service.listManifests(principal, status, limit, offset);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("count", items.size());
            body.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId(request));
        } catch (ApiErrorException ex) {
            return apiError(ex, request);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getManifest(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            PlatformIntegrationRecord record = service.getManifest(principal, id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId(request));
        } catch (ApiErrorException ex) {
            return apiError(ex, request);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateManifest(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateIntegrationRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            PlatformIntegrationRecord updated = service.updateManifest(principal, id, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId(request));
        } catch (ApiErrorException ex) {
            return apiError(ex, request);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteManifest(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteManifest(principal, id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId(request));
        } catch (ApiErrorException ex) {
            return apiError(ex, request);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            UsageSummaryResponse summary = service.getUsage(principal, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(summary);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId(request));
        } catch (ApiErrorException ex) {
            return apiError(ex, request);
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal =
                authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
        return service.openEventStream(principal);
    }

    private static ResponseEntity<Map<String, Object>> apiError(
            ApiErrorException ex, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", correlationId(request));
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(HttpStatus.valueOf(ex.getHttpStatus()))
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String correlationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return hdr == null || hdr.isBlank() ? UUID.randomUUID().toString() : hdr.trim();
    }
}
