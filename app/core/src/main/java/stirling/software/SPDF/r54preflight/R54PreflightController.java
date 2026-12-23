package stirling.software.SPDF.r54preflight;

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
import stirling.software.SPDF.r54preflight.R54PreflightModels.CreatePreflightRequest;
import stirling.software.SPDF.r54preflight.R54PreflightModels.EvaluatePreflightRequest;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightApiException;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightCreateResult;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightEvaluationResult;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightRecord;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightUsageRecord;
import stirling.software.SPDF.r54preflight.R54PreflightModels.UpdatePreflightRequest;

/** REST + SSE controller for R43-F54 (Booklet, N-Up, Crop & Print Preflight). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/booklet-n-up-crop-print-preflight",
    "/api/v2/rj_stirling_pdf/print-preflight"
})
public class R54PreflightController {

    private final R54PreflightService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R54PreflightController(R54PreflightService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createPreflight(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreatePreflightRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreatePreflightRequest effective = body;
            if (body != null
                    && (body.idempotencyKey() == null || body.idempotencyKey().isBlank())
                    && idempotencyKey != null
                    && !idempotencyKey.isBlank()) {
                effective =
                        new CreatePreflightRequest(
                                idempotencyKey.trim(),
                                body.jobName(),
                                body.impositionMode(),
                                body.bleedMm(),
                                body.colorSpace(),
                                body.minImageDpi());
            }
            PreflightCreateResult result =
                    service.createPreflight(
                            principal.tenantId(), principal.principalId(), corrId, effective);
            HttpStatus status = result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + result.record().version() + "\"")
                    .header("X-Idempotency-Replayed", Boolean.toString(result.idempotentReplay()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.record());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listPreflights(
            HttpServletRequest request,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<PreflightRecord> items =
                    service.listPreflights(
                            principal.tenantId(), status, limit == null ? 50 : limit);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("tenantId", principal.tenantId());
            resp.put("count", items.size());
            resp.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(resp);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getPreflight(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            PreflightRecord record = service.getPreflight(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updatePreflight(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdatePreflightRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            PreflightRecord updated =
                    service.updatePreflight(
                            principal.tenantId(), id, principal.principalId(), corrId, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @PostMapping(
            value = "/{id}/evaluate",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> evaluatePreflight(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody EvaluatePreflightRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            PreflightEvaluationResult eval =
                    service.evaluatePreflight(
                            principal.tenantId(), id, principal.principalId(), corrId, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(eval);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deletePreflight(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deletePreflight(principal.tenantId(), id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "limit", required = false) Integer limit) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<PreflightUsageRecord> items =
                    service.listUsage(principal.tenantId(), id, limit == null ? 50 : limit);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("tenantId", principal.tenantId());
            resp.put("count", items.size());
            resp.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(resp);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (PreflightApiException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request) {
        authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
        return new SseEmitter(60_000L);
    }

    private static ResponseEntity<Map<String, Object>> apiError(
            PreflightApiException ex, String corrId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", corrId);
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
