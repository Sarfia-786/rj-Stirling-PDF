package stirling.software.SPDF.r51pdfdiff;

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
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.ApiErrorException;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.CreatePdfDiffRequest;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.CreatePdfDiffResult;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.PdfDiffRecord;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UpdatePdfDiffRequest;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UsageSummaryResponse;

/** REST + SSE controller for R43-F51 (Pixel + Structural PDF Diff Comparator). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/pixel-structural-pdf-diff-comparator",
    "/api/v2/rj_stirling_pdf/pdf-diff"
})
public class R51PdfDiffController {

    private final R51PdfDiffService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R51PdfDiffController(R51PdfDiffService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createDiffJob(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreatePdfDiffRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreatePdfDiffResult result = service.createDiffJob(principal, idempotencyKey, body);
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
    public ResponseEntity<?> listDiffJobs(
            HttpServletRequest request,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<PdfDiffRecord> items = service.listDiffJobs(principal, status, limit, offset);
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
    public ResponseEntity<?> getDiffJob(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            PdfDiffRecord record = service.getDiffJob(principal, id);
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
    public ResponseEntity<?> updateDiffJob(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdatePdfDiffRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            PdfDiffRecord updated = service.updateDiffJob(principal, id, body);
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
    public ResponseEntity<?> deleteDiffJob(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteDiffJob(principal, id);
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
