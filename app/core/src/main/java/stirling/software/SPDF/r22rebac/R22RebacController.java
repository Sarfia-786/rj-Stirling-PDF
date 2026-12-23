package stirling.software.SPDF.r22rebac;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r22rebac.R22RebacModels.CheckPermissionRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.DegradedModeRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacAuditTransition;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacDecisionRecord;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacTenantUsage;
import stirling.software.SPDF.r22rebac.R22RebacModels.ResolveIncidentRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.WriteTupleRequest;
import stirling.software.SPDF.r22rebac.R22RebacService.BadRequestException;
import stirling.software.SPDF.r22rebac.R22RebacService.CheckEvaluationResult;
import stirling.software.SPDF.r22rebac.R22RebacService.ConflictException;
import stirling.software.SPDF.r22rebac.R22RebacService.ForbiddenTenantException;
import stirling.software.SPDF.r22rebac.R22RebacService.NotFoundException;
import stirling.software.SPDF.r22rebac.R22RebacService.RateLimitExceededException;
import stirling.software.SPDF.r22rebac.R22RebacService.ServiceDegradedException;
import stirling.software.SPDF.r22rebac.R22RebacService.TupleWriteResult;

/**
 * Fail-closed REST and SSE controller for Feature R43-F09 (R22 Authzed ReBAC & Tenant Isolation).
 * All endpoints authenticate exclusively through PlatformAuthGuard.
 */
@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/r22-authzed-rebac-tenant-isolation")
public class R22RebacController {

    private final PlatformAuthGuard authGuard;
    private final R22RebacService rebacService;

    @Autowired
    public R22RebacController(PlatformAuthGuard authGuard, R22RebacService rebacService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.rebacService = Objects.requireNonNull(rebacService, "rebacService must not be null");
    }

    @PostMapping(
            path = "/tuples",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> writeTuple(
            HttpServletRequest request, @RequestBody WriteTupleRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            TupleWriteResult result =
                    rebacService.writeTuple(principal.tenantId(), principal.principalId(), body);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tuple", result.tuple());
            response.put("zedToken", result.zedToken());
            response.put("revision", result.revision());
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.status(HttpStatus.CREATED)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @PostMapping(
            path = "/checks",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> evaluateCheck(
            HttpServletRequest request, @RequestBody CheckPermissionRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            CheckEvaluationResult result =
                    rebacService.evaluateCheck(principal.tenantId(), principal.principalId(), body);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("record", result.record());
            response.put("replayed", result.replayed());
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @GetMapping(path = "/checks/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getCheck(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            RebacDecisionRecord record = rebacService.getCheck(principal.tenantId(), id);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("record", record);
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @PatchMapping(
            path = "/checks/{id}/resolve",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> resolveCheck(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody ResolveIncidentRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            RebacDecisionRecord updated =
                    rebacService.resolveCheck(
                            principal.tenantId(), principal.principalId(), id, body);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("record", updated);
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @DeleteMapping(path = "/checks/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteCheck(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            rebacService.deleteCheck(principal.tenantId(), id);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("deleted", true);
            response.put("id", id);
            response.put("tenantId", principal.tenantId());
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @GetMapping(path = "/checks/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamCheck(
            HttpServletRequest request, @PathVariable("id") String id) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        RebacDecisionRecord record = rebacService.getCheck(principal.tenantId(), id);

        SseEmitter emitter = new SseEmitter(15_000L);
        try {
            Map<String, Object> decisionPayload = new LinkedHashMap<>();
            decisionPayload.put("eventType", R22RebacService.EVENT_TYPE);
            decisionPayload.put("record", record);
            decisionPayload.put("correlationId", principal.correlationId());
            emitter.send(
                    SseEmitter.event()
                            .id(record.id() + ":v" + record.version())
                            .name("rebac.decision")
                            .data(decisionPayload, MediaType.APPLICATION_JSON));

            for (RebacAuditTransition transition : record.auditTrail()) {
                emitter.send(
                        SseEmitter.event()
                                .id(transition.auditId())
                                .name("rebac.audit")
                                .data(transition, MediaType.APPLICATION_JSON));
            }
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    @GetMapping(path = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            RebacTenantUsage usage = rebacService.getTenantUsage(principal.tenantId());
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("usage", usage);
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @PostMapping(
            path = "/degraded-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> toggleDegradedMode(
            HttpServletRequest request, @RequestBody DegradedModeRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(request, null);
            if (body == null) {
                throw new BadRequestException("Degraded mode payload is required");
            }
            boolean active = rebacService.setDegradedMode(principal.tenantId(), body.enabled());
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tenantId", principal.tenantId());
            response.put("degradedMode", active);
            response.put("fallbackPolicy", "SES-2_READ_ONLY_CACHED_TUPLES");
            response.put("reason", body.reason() == null ? "" : body.reason());
            response.put("eventType", R22RebacService.EVENT_TYPE);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler({
        BadRequestException.class,
        ForbiddenTenantException.class,
        NotFoundException.class,
        ConflictException.class,
        RateLimitExceededException.class,
        ServiceDegradedException.class
    })
    public ResponseEntity<Map<String, Object>> handleDomainException(
            RuntimeException ex, HttpServletRequest request) {
        return mapDomainException(ex, resolveCorrelationId(request));
    }

    private ResponseEntity<Map<String, Object>> mapDomainException(
            RuntimeException ex, String correlationId) {
        if (ex instanceof BadRequestException) {
            return buildErrorResponse(
                    400, "INVALID_REQUEST", ex.getMessage(), false, false, correlationId, null);
        }
        if (ex instanceof ForbiddenTenantException) {
            return buildErrorResponse(
                    403,
                    "CROSS_TENANT_FORBIDDEN",
                    ex.getMessage(),
                    false,
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof NotFoundException) {
            return buildErrorResponse(
                    404, "RECORD_NOT_FOUND", ex.getMessage(), false, false, correlationId, null);
        }
        if (ex instanceof ConflictException conflict) {
            return buildErrorResponse(
                    409,
                    conflict.getErrorCode(),
                    conflict.getMessage(),
                    false,
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof RateLimitExceededException rl) {
            return buildErrorResponse(
                    429,
                    "RATE_LIMIT_EXCEEDED",
                    rl.getMessage(),
                    true,
                    false,
                    correlationId,
                    rl.getRetryAfterSeconds());
        }
        if (ex instanceof ServiceDegradedException) {
            return buildErrorResponse(
                    503, "DEGRADED_READ_ONLY", ex.getMessage(), true, true, correlationId, null);
        }
        throw ex;
    }

    private ResponseEntity<Map<String, Object>> buildErrorResponse(
            int status,
            String code,
            String message,
            boolean retryable,
            boolean degradedFallbackUsed,
            String correlationId,
            Long retryAfterSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("degradedFallbackUsed", degradedFallbackUsed);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        ResponseEntity.BodyBuilder builder =
                ResponseEntity.status(status)
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON);
        if (retryAfterSeconds != null) {
            builder.header("Retry-After", Long.toString(retryAfterSeconds));
        }
        return builder.body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
