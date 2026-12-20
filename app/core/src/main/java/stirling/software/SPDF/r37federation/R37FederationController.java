package stirling.software.SPDF.r37federation;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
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
import stirling.software.SPDF.r37federation.R37FederationModels.ApiErrorException;
import stirling.software.SPDF.r37federation.R37FederationModels.CreateShareRequest;
import stirling.software.SPDF.r37federation.R37FederationModels.CreateShareResult;
import stirling.software.SPDF.r37federation.R37FederationModels.FederatedShareRecord;
import stirling.software.SPDF.r37federation.R37FederationModels.UpdateShareRequest;
import stirling.software.SPDF.r37federation.R37FederationModels.UsageSummaryResponse;

/** Dual-route REST controller for R43-F37 Cross-Org Federated Sharing & Data Marketplace. */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/cross-org-federated-sharing-data-marketplace",
    "/api/v2/rj_stirling_pdf/federated-sharing"
})
public class R37FederationController {

    private final R37FederationService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R37FederationController(R37FederationService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createShare(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateShareRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateShareResult result =
                    service.createShare(
                            principal.tenantId(),
                            principal.principalId(),
                            idempotencyKey,
                            correlationId,
                            body);
            int status = result.replayed() ? 200 : 201;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotent-Replay", String.valueOf(result.replayed()))
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.share());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listShares(
            HttpServletRequest request,
            @RequestParam(value = "status", required = false) String status) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<FederatedShareRecord> shares =
                    service.listShares(
                            principal.tenantId(), principal.principalId(), status, correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(shares);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getShare(HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            FederatedShareRecord share =
                    service.getShare(
                            principal.tenantId(), principal.principalId(), id, correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(share);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateShare(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateShareRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            FederatedShareRecord updated =
                    service.updateShare(
                            principal.tenantId(), principal.principalId(), id, correlationId, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping(value = "/{id}")
    public ResponseEntity<?> deleteShare(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteShare(principal.tenantId(), principal.principalId(), id, correlationId);
            return ResponseEntity.noContent()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            UsageSummaryResponse summary = service.getUsageSummary(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(summary);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            SseEmitter emitter = service.subscribeEvents(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ApiErrorException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> toErrorResponse(
            ApiErrorException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .header("X-Correlation-Id", correlationId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
