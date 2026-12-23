package stirling.software.SPDF.r77stampqr;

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
import stirling.software.SPDF.r77stampqr.R77StampQrModels.ApiErrorException;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.CreateStampQrAssetRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.CreateStampQrAssetResult;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.StampQrAssetRecord;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UpdateStampQrAssetRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UsageSummaryResponse;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.VerifySealRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.VerifySealResponse;

/** REST + SSE controller for R43-F77 (Custom Stamp, QR & Seal Library). */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library",
    "/api/v2/rj_stirling_pdf/stamp-qr-library"
})
public class R77StampQrController {

    private final R77StampQrService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R77StampQrController(R77StampQrService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createAsset(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateStampQrAssetRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateStampQrAssetResult result =
                    service.createAsset(principal, idempotencyKey, body, corrId);
            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + result.record().version() + "\"")
                    .header("X-Idempotency-Replayed", Boolean.toString(result.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.record());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listAssets(
            HttpServletRequest request,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "assetType", required = false) String assetType,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "offset", required = false) Integer offset) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<StampQrAssetRecord> items =
                    service.listAssets(principal, status, assetType, limit, offset);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("count", items.size());
            body.put("items", items);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getAsset(HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            StampQrAssetRecord record = service.getAsset(principal, id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateAsset(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateStampQrAssetRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            StampQrAssetRecord updated = service.updateAsset(principal, id, body, corrId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.ETAG, "\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteAsset(
            HttpServletRequest request, @PathVariable("id") String id) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteAsset(principal, id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @PostMapping(
            value = "/{id}/verify-seal",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> verifySeal(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) VerifySealRequest body) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            String candidate = body == null ? null : body.sealHmac();
            VerifySealResponse result = service.verifySeal(principal, id, candidate);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "limit", required = false) Integer limit) {
        String corrId = correlationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            UsageSummaryResponse summary = service.getUsage(principal, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(summary);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, corrId);
        } catch (ApiErrorException ex) {
            return apiError(ex, corrId);
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal =
                authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
        return service.openEventStream(principal);
    }

    private static ResponseEntity<Map<String, Object>> apiError(
            ApiErrorException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", correlationId);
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
