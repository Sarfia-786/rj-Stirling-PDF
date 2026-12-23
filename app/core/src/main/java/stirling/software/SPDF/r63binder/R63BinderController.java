package stirling.software.SPDF.r63binder;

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
import stirling.software.SPDF.r63binder.R63BinderModels.ClosingBinderRecord;
import stirling.software.SPDF.r63binder.R63BinderModels.CreateBinderRequest;
import stirling.software.SPDF.r63binder.R63BinderModels.R63BinderException;
import stirling.software.SPDF.r63binder.R63BinderModels.ServiceResult;
import stirling.software.SPDF.r63binder.R63BinderModels.UpdateBinderRequest;
import stirling.software.SPDF.r63binder.R63BinderModels.UsageLedgerRecord;

/** REST + SSE controller for R43-F63 (Portfolio & Closing-Binder Assembler). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/portfolio-closing-binder-assembler",
    "/api/v2/rj_stirling_pdf/closing-binder"
})
public class R63BinderController {

    private final R63BinderService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R63BinderController(R63BinderService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createBinder(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateBinderRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            ServiceResult<ClosingBinderRecord> result =
                    service.createBinder(
                            principal.tenantId(),
                            principal.principalId(),
                            idempotencyKey,
                            body,
                            corrId);
            return ResponseEntity.status(HttpStatus.valueOf(result.httpStatus()))
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + result.body().version() + "\"")
                    .header("X-Idempotency-Replayed", Boolean.toString(result.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.body());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R63BinderException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listBinders(
            HttpServletRequest request,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<ClosingBinderRecord> items =
                    service.listBinders(
                            principal.tenantId(),
                            limit == null ? 50 : limit,
                            offset == null ? 0 : offset);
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
        } catch (R63BinderException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getBinder(HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            ClosingBinderRecord record =
                    service.getBinder(principal.tenantId(), principal.principalId(), id, corrId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R63BinderException ex) {
            return apiError(ex, corrId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateBinder(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateBinderRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            ClosingBinderRecord updated =
                    service.updateBinder(
                            principal.tenantId(), principal.principalId(), id, body, corrId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R63BinderException ex) {
            return apiError(ex, corrId);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteBinder(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteBinder(principal.tenantId(), principal.principalId(), id, corrId);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R63BinderException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "binderId", required = false) String binderId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<UsageLedgerRecord> items =
                    service.listUsage(principal.tenantId(), binderId, limit == null ? 50 : limit);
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
        } catch (R63BinderException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal =
                authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
        return service.subscribeEvents(principal.tenantId());
    }

    private static ResponseEntity<Map<String, Object>> apiError(
            R63BinderException ex, String corrId) {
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
