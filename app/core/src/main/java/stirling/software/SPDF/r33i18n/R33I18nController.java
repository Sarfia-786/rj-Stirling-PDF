package stirling.software.SPDF.r33i18n;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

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
import stirling.software.SPDF.r33i18n.R33I18nModels.CreatePackRequest;
import stirling.software.SPDF.r33i18n.R33I18nModels.CreatePackResult;
import stirling.software.SPDF.r33i18n.R33I18nModels.DeletePackResult;
import stirling.software.SPDF.r33i18n.R33I18nModels.I18nCompliancePack;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33DomainException;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33RateLimitException;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33ValidationException;
import stirling.software.SPDF.r33i18n.R33I18nModels.UpdatePackRequest;
import stirling.software.SPDF.r33i18n.R33I18nModels.UpdatePackResult;
import stirling.software.SPDF.r33i18n.R33I18nModels.UsageSummary;

/**
 * REST controller for R43-F33 (Full i18n, RTL &amp; Regional Compliance Pack), mapped to both the
 * canonical feature path and short alias.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/full-i18n-rtl-regional-compliance-pack",
    "/api/v2/rj_stirling_pdf/i18n-compliance"
})
public class R33I18nController {

    private final R33I18nService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R33I18nController(R33I18nService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping("")
    public ResponseEntity<Map<String, Object>> createPack(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CreatePackRequest body) {
        return execute(
                request,
                () -> {
                    PlatformAuthPrincipal principal =
                            authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
                    CreatePackResult result =
                            service.createPack(
                                    principal.tenantId(),
                                    principal.principalId(),
                                    idempotencyKey,
                                    body);
                    HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("pack", result.pack());
                    payload.put("replayed", result.replayed());
                    payload.put("event", result.event());
                    return ResponseEntity.status(status)
                            .cacheControl(CacheControl.noStore())
                            .header("X-Idempotency-Replayed", Boolean.toString(result.replayed()))
                            .header(HttpHeaders.ETAG, "\"" + result.pack().version() + "\"")
                            .body(payload);
                });
    }

    @GetMapping("")
    public ResponseEntity<Map<String, Object>> listPacks(
            HttpServletRequest request,
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "complianceRegime", required = false) String complianceRegime,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "offset", defaultValue = "0") int offset) {
        return execute(
                request,
                () -> {
                    PlatformAuthPrincipal principal =
                            authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
                    List<I18nCompliancePack> items =
                            service.listPacks(
                                    principal.tenantId(),
                                    principal.principalId(),
                                    locale,
                                    complianceRegime,
                                    status,
                                    limit,
                                    offset);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("tenantId", principal.tenantId());
                    payload.put("count", items.size());
                    payload.put("items", items);
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
                });
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getPack(
            HttpServletRequest request, @PathVariable("id") String id) {
        return execute(
                request,
                () -> {
                    PlatformAuthPrincipal principal =
                            authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
                    I18nCompliancePack pack =
                            service.getPack(principal.tenantId(), principal.principalId(), id);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("pack", pack);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .header(HttpHeaders.ETAG, "\"" + pack.version() + "\"")
                            .body(payload);
                });
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updatePack(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) UpdatePackRequest body) {
        return execute(
                request,
                () -> {
                    PlatformAuthPrincipal principal =
                            authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
                    Long headerVersion = parseIfMatchVersion(ifMatch);
                    UpdatePackResult result =
                            service.updatePack(
                                    principal.tenantId(),
                                    principal.principalId(),
                                    id,
                                    headerVersion,
                                    body);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("pack", result.pack());
                    payload.put("event", result.event());
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .header(HttpHeaders.ETAG, "\"" + result.pack().version() + "\"")
                            .body(payload);
                });
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deletePack(
            HttpServletRequest request, @PathVariable("id") String id) {
        return execute(
                request,
                () -> {
                    PlatformAuthPrincipal principal =
                            authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
                    DeletePackResult result =
                            service.deletePack(principal.tenantId(), principal.principalId(), id);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("id", result.id());
                    payload.put("status", result.status());
                    payload.put("deleted", result.deleted());
                    payload.put("event", result.event());
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
                });
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return execute(
                request,
                () -> {
                    PlatformAuthPrincipal principal =
                            authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
                    UsageSummary summary = service.getUsage(principal.tenantId(), limit);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("tenantId", summary.tenantId());
                    payload.put("totalOperations", summary.totalOperations());
                    payload.put("totalUnits", summary.totalUnits());
                    payload.put("byOperation", summary.byOperation());
                    payload.put("byRegime", summary.byRegime());
                    payload.put("recentEntries", summary.recentEntries());
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
                });
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal =
                authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
        return service.subscribeStream(principal.tenantId());
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return buildAuthErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler(R33DomainException.class)
    public ResponseEntity<Map<String, Object>> handleDomainException(
            R33DomainException ex, HttpServletRequest request) {
        return buildDomainErrorResponse(ex, resolveCorrelationId(request));
    }

    private ResponseEntity<Map<String, Object>> execute(
            HttpServletRequest request, Supplier<ResponseEntity<Map<String, Object>>> action) {
        String correlationId = resolveCorrelationId(request);
        try {
            return action.get();
        } catch (PlatformAuthException ex) {
            return buildAuthErrorResponse(ex, correlationId);
        } catch (R33DomainException ex) {
            return buildDomainErrorResponse(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> buildAuthErrorResponse(
            PlatformAuthException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(HttpStatus.valueOf(ex.getHttpStatus()))
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static ResponseEntity<Map<String, Object>> buildDomainErrorResponse(
            R33DomainException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        ResponseEntity.BodyBuilder builder =
                ResponseEntity.status(HttpStatus.valueOf(ex.getHttpStatus()))
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON);
        if (ex instanceof R33RateLimitException rateEx) {
            body.put("retryAfterSeconds", rateEx.getRetryAfterSeconds());
            builder.header(HttpHeaders.RETRY_AFTER, Long.toString(rateEx.getRetryAfterSeconds()));
        }
        return builder.body(body);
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
            throw new R33ValidationException(
                    "INVALID_IF_MATCH", "If-Match header must contain a valid numeric version");
        }
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
