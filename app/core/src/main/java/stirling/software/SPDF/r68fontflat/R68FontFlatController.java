package stirling.software.SPDF.r68fontflat;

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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.CreateProfileRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FlattenStrategy;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatException;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatProfileRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatUsageRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.OperationResult;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.ProfileListResponse;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.ProfileStatus;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.TransitionRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.UpdateProfileRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.UsageListResponse;

/**
 * REST controller for R43-F68 (Font Subset, Embed &amp; Outline Flattener). All endpoints enforce
 * fail-closed authentication, tenant isolation, and RBAC via {@link PlatformAuthGuard}.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/font-subset-embed-outline-flattener",
    "/api/v2/rj_stirling_pdf/font-flattener"
})
public class R68FontFlatController {

    private final R68FontFlatService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R68FontFlatController(R68FontFlatService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createProfile(
            HttpServletRequest request, @RequestBody CreateProfileRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String idemHeader = request.getHeader("Idempotency-Key");
            OperationResult result =
                    service.createProfile(
                            principal.tenantId(),
                            principal.principalId(),
                            correlationId,
                            idemHeader,
                            body);
            HttpStatus status = result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .header("X-Idempotent-Replay", String.valueOf(result.idempotentReplay()))
                    .body(result);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listProfiles(
            HttpServletRequest request,
            @RequestParam(required = false) ProfileStatus status,
            @RequestParam(required = false) FlattenStrategy strategy,
            @RequestParam(required = false) Integer limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<FontFlatProfileRecord> items =
                    service.listProfiles(principal.tenantId(), status, strategy, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(new ProfileListResponse(items, items.size(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getProfile(HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            FontFlatProfileRecord profile =
                    service.getProfile(
                            principal.tenantId(), id, principal.principalId(), correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(profile);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateProfile(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateProfileRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            FontFlatProfileRecord updated =
                    service.updateProfile(
                            principal.tenantId(), id, principal.principalId(), correlationId, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/{id}/transition",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> transitionProfile(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody TransitionRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            FontFlatProfileRecord updated =
                    service.transitionStatus(
                            principal.tenantId(), id, principal.principalId(), correlationId, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/{id}/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(required = false) Integer limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<FontFlatUsageRecord> items = service.listUsage(principal.tenantId(), id, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(new UsageListResponse(id, items, items.size(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteProfile(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteProfile(principal.tenantId(), id, principal.principalId(), correlationId);
            return ResponseEntity.noContent()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (FontFlatException ex) {
            return toErrorResponse(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> toErrorResponse(
            FontFlatException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Correlation-Id", correlationId)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String header = request.getHeader("X-Correlation-Id");
        return (header == null || header.isBlank()) ? UUID.randomUUID().toString() : header.trim();
    }
}
