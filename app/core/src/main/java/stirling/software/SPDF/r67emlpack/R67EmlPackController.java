package stirling.software.SPDF.r67emlpack;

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
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.CreateEmlPackRequest;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackException;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackUsageRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.UpdateEmlPackRequest;
import stirling.software.SPDF.r67emlpack.R67EmlPackService.CreateResult;

/**
 * REST controller for R43-F67 Portfolio Attachment & Email EML Packs.
 *
 * <p>Enforces fail-closed server-side authentication and tenant isolation via {@link
 * PlatformAuthGuard}.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/portfolio-attachment-email-eml-pack",
    "/api/v2/rj_stirling_pdf/eml-pack"
})
public class R67EmlPackController {

    private final R67EmlPackService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R67EmlPackController(R67EmlPackService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createPack(
            @RequestBody CreateEmlPackRequest body, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String headerIdempotencyKey = request.getHeader("X-Idempotency-Key");
            CreateResult result =
                    service.createPack(
                            principal.tenantId(),
                            principal.principalId(),
                            correlationId,
                            headerIdempotencyKey,
                            body);
            HttpStatus status = result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .header("X-Idempotent-Replay", Boolean.toString(result.idempotentReplay()))
                    .body(result.record());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (EmlPackException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/{packId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getPack(@PathVariable String packId, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            EmlPackRecord record =
                    service.getPack(
                            principal.tenantId(), packId, principal.principalId(), correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (EmlPackException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listPacks(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<EmlPackRecord> packs = service.listPacks(principal.tenantId(), status, limit);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(packs);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (EmlPackException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/{packId}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updatePack(
            @PathVariable String packId,
            @RequestBody UpdateEmlPackRequest body,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            EmlPackRecord updated =
                    service.updatePack(
                            principal.tenantId(),
                            packId,
                            principal.principalId(),
                            correlationId,
                            body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (EmlPackException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping("/{packId}")
    public ResponseEntity<?> deletePack(@PathVariable String packId, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deletePack(principal.tenantId(), packId);
            return ResponseEntity.noContent()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (EmlPackException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/{packId}/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(@PathVariable String packId, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<EmlPackUsageRecord> usage = service.listUsage(principal.tenantId(), packId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .body(usage);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (EmlPackException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> toDomainErrorResponse(
            EmlPackException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
