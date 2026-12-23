package stirling.software.SPDF.r57xrefrepair;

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

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.ApiErrorBody;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.CreateXrefRepairRequest;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.R57XrefRepairException;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.ServiceResult;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UpdateXrefRepairRequest;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UsageLedgerRecord;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.XrefRepairRecord;

/** REST controller for R43-F57 (Corrupt & Truncated PDF XRef Repair, Part of #6). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/corrupt-truncated-pdf-xref-repair",
    "/api/v2/rj_stirling_pdf/xref-repair"
})
public class R57XrefRepairController {

    private final R57XrefRepairService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R57XrefRepairController(R57XrefRepairService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createRepair(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateXrefRepairRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            ServiceResult<XrefRepairRecord> result =
                    service.createRepair(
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
        } catch (R57XrefRepairException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listRepairs(
            HttpServletRequest request,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<XrefRepairRecord> items =
                    service.listRepairs(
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
        } catch (R57XrefRepairException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getRepair(HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            XrefRepairRecord record = service.getRepair(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R57XrefRepairException ex) {
            return apiError(ex, corrId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateRepair(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody UpdateXrefRepairRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            Integer ifMatchVersion = parseIfMatchVersion(ifMatch);
            XrefRepairRecord updated =
                    service.updateRepair(
                            principal.tenantId(),
                            principal.principalId(),
                            id,
                            body,
                            ifMatchVersion,
                            corrId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R57XrefRepairException ex) {
            return apiError(ex, corrId);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteRepair(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteRepair(principal.tenantId(), id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R57XrefRepairException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "limit", required = false) Integer limit) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<UsageLedgerRecord> items =
                    service.listUsage(principal.tenantId(), id, limit == null ? 50 : limit);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("tenantId", principal.tenantId());
            resp.put("repairId", id);
            resp.put("count", items.size());
            resp.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(resp);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (R57XrefRepairException ex) {
            return apiError(ex, corrId);
        }
    }

    private static Integer parseIfMatchVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String cleaned = ifMatch.trim().replace("\"", "").replace("W/", "").trim();
        try {
            return Integer.parseInt(cleaned);
        } catch (NumberFormatException ex) {
            throw new R57XrefRepairException(
                    400, "INVALID_IF_MATCH", "If-Match header must be a numeric version", false);
        }
    }

    private static ResponseEntity<ApiErrorBody> apiError(R57XrefRepairException ex, String corrId) {
        ApiErrorBody body =
                new ApiErrorBody(
                        ex.getErrorCode(),
                        ex.getMessage(),
                        ex.isRetryable(),
                        false,
                        corrId,
                        Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String correlationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
