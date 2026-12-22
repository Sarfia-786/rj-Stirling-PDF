package stirling.software.SPDF.r39desktop;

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
import org.springframework.web.bind.annotation.ExceptionHandler;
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
import stirling.software.SPDF.r39desktop.R39DesktopModels.ApiErrorException;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CreateReleaseRequest;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CreateReleaseResult;
import stirling.software.SPDF.r39desktop.R39DesktopModels.DesktopReleaseRecord;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UpdateReleaseRequest;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UsageSummaryResponse;

/**
 * REST + SSE controller for R43-F39 (Standalone Desktop Application). Mapped to both canonical and
 * short alias paths with fail-closed auth and {@code Cache-Control: no-store} on every response.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/standalone-desktop-application",
    "/api/v2/rj_stirling_pdf/desktop-app"
})
public class R39DesktopController {

    private final R39DesktopService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R39DesktopController(R39DesktopService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createRelease(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateReleaseRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateReleaseResult result = service.createRelease(principal, idempotencyKey, body);
            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + result.release().version() + "\"")
                    .header("X-Idempotency-Replayed", Boolean.toString(result.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.release());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listReleases(
            HttpServletRequest request,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "platformTarget", required = false) String platformTarget,
            @RequestParam(value = "releaseChannel", required = false) String releaseChannel,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<DesktopReleaseRecord> items =
                    service.listReleases(
                            principal, status, platformTarget, releaseChannel, limit, offset);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tenantId", principal.tenantId());
            response.put("count", items.size());
            response.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getRelease(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            DesktopReleaseRecord record = service.getRelease(principal, id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateRelease(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody UpdateReleaseRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            Long headerVersion = parseIfMatchVersion(ifMatch);
            DesktopReleaseRecord updated =
                    service.updateRelease(principal, id, headerVersion, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteRelease(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteRelease(principal, id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            UsageSummaryResponse summary = service.getUsageSummary(principal, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(summary);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            SseEmitter emitter = service.openEventStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
        } catch (ApiErrorException ex) {
            return apiErrorResponse(ex, request);
        }
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler(ApiErrorException.class)
    public ResponseEntity<Map<String, Object>> handleApiError(
            ApiErrorException ex, HttpServletRequest request) {
        return apiErrorResponse(ex, request);
    }

    private ResponseEntity<Map<String, Object>> apiErrorResponse(
            ApiErrorException ex, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", resolveCorrelationId(request));
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(HttpStatus.valueOf(ex.getHttpStatus()))
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static Long parseIfMatchVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String cleaned = ifMatch.trim();
        if (cleaned.startsWith("W/")) {
            cleaned = cleaned.substring(2).trim();
        }
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        try {
            return Long.parseLong(cleaned);
        } catch (NumberFormatException ex) {
            throw new ApiErrorException(
                    400,
                    "INVALID_IF_MATCH",
                    "If-Match header must contain a valid numeric version");
        }
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
