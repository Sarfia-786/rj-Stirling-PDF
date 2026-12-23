package stirling.software.SPDF.r55acroform;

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
import stirling.software.SPDF.r55acroform.R55AcroFormModels.AcroFormTemplateRecord;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.CreateAcroFormRequest;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.R55AcroFormException;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.ServiceResult;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.UpdateAcroFormRequest;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.UsageLedgerRecord;

/** REST + SSE controller for R43-F55 (Interactive AcroForm Builder & Flatten). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/interactive-acroform-builder-flatten",
    "/api/v2/rj_stirling_pdf/acroform-builder"
})
public class R55AcroFormController {

    private final R55AcroFormService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R55AcroFormController(R55AcroFormService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createTemplate(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateAcroFormRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            ServiceResult<AcroFormTemplateRecord> result =
                    service.createTemplate(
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
        } catch (R55AcroFormException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listTemplates(
            HttpServletRequest request,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<AcroFormTemplateRecord> items =
                    service.listTemplates(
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
        } catch (R55AcroFormException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getTemplate(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            AcroFormTemplateRecord record =
                    service.getTemplate(principal.tenantId(), principal.principalId(), id, corrId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R55AcroFormException ex) {
            return apiError(ex, corrId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateTemplate(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateAcroFormRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            AcroFormTemplateRecord updated =
                    service.updateTemplate(
                            principal.tenantId(), principal.principalId(), id, body, corrId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R55AcroFormException ex) {
            return apiError(ex, corrId);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteTemplate(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteTemplate(principal.tenantId(), principal.principalId(), id, corrId);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R55AcroFormException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "formId", required = false) String formId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<UsageLedgerRecord> items =
                    service.listUsage(principal.tenantId(), formId, limit == null ? 50 : limit);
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
        } catch (R55AcroFormException ex) {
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
            R55AcroFormException ex, String corrId) {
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
