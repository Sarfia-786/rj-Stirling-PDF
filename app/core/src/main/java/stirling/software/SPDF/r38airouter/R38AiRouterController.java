package stirling.software.SPDF.r38airouter;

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
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRouterTenantUsage;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingAuditTransition;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingTraceRecord;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.DegradedModeRequest;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.DegradedModeResponse;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.RoutePromptRequest;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.UpdateTraceStateRequest;
import stirling.software.SPDF.r38airouter.R38AiRouterService.ConflictException;
import stirling.software.SPDF.r38airouter.R38AiRouterService.DlpBlockedException;
import stirling.software.SPDF.r38airouter.R38AiRouterService.InvalidRoutingRequestException;
import stirling.software.SPDF.r38airouter.R38AiRouterService.NotFoundException;
import stirling.software.SPDF.r38airouter.R38AiRouterService.RouteExecutionResult;
import stirling.software.SPDF.r38airouter.R38AiRouterService.TenantAccessDeniedException;
import stirling.software.SPDF.r38airouter.R38AiRouterService.TraceDetailsResult;

/**
 * Fail-closed REST and SSE controller for R38 Unified AI Router and DLP Guardrails. Every endpoint
 * authenticates strictly through {@link PlatformAuthGuard}.
 */
@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/r38-unified-ai-router-dlp-guardrails")
public class R38AiRouterController {

    private final R38AiRouterService routerService;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R38AiRouterController(R38AiRouterService routerService, PlatformAuthGuard authGuard) {
        this.routerService =
                Objects.requireNonNull(routerService, "routerService must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "/routes",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createRoute(
            @RequestBody(required = false) RoutePromptRequest body, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            RouteExecutionResult result =
                    routerService.routePrompt(principal.tenantId(), principal.principalId(), body);
            AiRoutingTraceRecord trace = result.trace();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contract", R38AiRouterService.CONTRACT_ID);
            payload.put("eventType", R38AiRouterService.EVENT_TYPE);
            payload.put("idempotentReplay", result.idempotentReplay());
            payload.put("trace", trace);
            payload.put("correlationId", correlationId);
            HttpStatus status = result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotent-Replay", Boolean.toString(result.idempotentReplay()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DlpBlockedException ex) {
            return buildDlpBlockedResponse(ex, correlationId);
        } catch (InvalidRoutingRequestException ex) {
            return buildErrorResponse(
                    HttpStatus.BAD_REQUEST, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return buildErrorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/routes/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getRoute(@PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            TraceDetailsResult details = routerService.getTraceDetails(principal.tenantId(), id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contract", R38AiRouterService.CONTRACT_ID);
            payload.put("eventType", R38AiRouterService.EVENT_TYPE);
            payload.put("trace", details.trace());
            payload.put("auditTrail", details.auditTrail());
            payload.put("receiptVerified", details.receiptVerified());
            payload.put("auditChainVerified", details.auditChainVerified());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (TenantAccessDeniedException ex) {
            return buildErrorResponse(
                    HttpStatus.FORBIDDEN, "TENANT_MISMATCH", ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return buildErrorResponse(
                    HttpStatus.NOT_FOUND, "TRACE_NOT_FOUND", ex.getMessage(), correlationId);
        }
    }

    @PatchMapping(
            value = "/routes/{id}/state",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateRouteState(
            @PathVariable("id") String id,
            @RequestBody(required = false) UpdateTraceStateRequest body,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            AiRoutingTraceRecord updated =
                    routerService.updateTraceState(
                            principal.tenantId(), id, principal.principalId(), body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contract", R38AiRouterService.CONTRACT_ID);
            payload.put("eventType", R38AiRouterService.EVENT_TYPE);
            payload.put("trace", updated);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (TenantAccessDeniedException ex) {
            return buildErrorResponse(
                    HttpStatus.FORBIDDEN, "TENANT_MISMATCH", ex.getMessage(), correlationId);
        } catch (InvalidRoutingRequestException ex) {
            return buildErrorResponse(
                    HttpStatus.BAD_REQUEST, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return buildErrorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return buildErrorResponse(
                    HttpStatus.NOT_FOUND, "TRACE_NOT_FOUND", ex.getMessage(), correlationId);
        }
    }

    @DeleteMapping(value = "/routes/{id}")
    public ResponseEntity<?> deleteRoute(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            routerService.deleteTrace(principal.tenantId(), id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (TenantAccessDeniedException ex) {
            return buildErrorResponse(
                    HttpStatus.FORBIDDEN, "TENANT_MISMATCH", ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return buildErrorResponse(
                    HttpStatus.NOT_FOUND, "TRACE_NOT_FOUND", ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/routes/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamRoute(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            TraceDetailsResult details = routerService.getTraceDetails(principal.tenantId(), id);
            SseEmitter emitter = new SseEmitter(10_000L);
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(details.trace().id())
                                .name("routing_decision")
                                .data(details.trace(), MediaType.APPLICATION_JSON));
                for (AiRoutingAuditTransition entry : details.auditTrail()) {
                    emitter.send(
                            SseEmitter.event()
                                    .id(entry.id())
                                    .name("audit_transition")
                                    .data(entry, MediaType.APPLICATION_JSON));
                }
                Map<String, Object> completion = new LinkedHashMap<>();
                completion.put("traceId", details.trace().id());
                completion.put("state", details.trace().state());
                completion.put("receiptVerified", details.receiptVerified());
                completion.put("auditChainVerified", details.auditChainVerified());
                completion.put("eventType", R38AiRouterService.EVENT_TYPE);
                emitter.send(
                        SseEmitter.event()
                                .id(details.trace().id() + "-done")
                                .name("stream_complete")
                                .data(completion, MediaType.APPLICATION_JSON));
                emitter.complete();
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (TenantAccessDeniedException ex) {
            return buildErrorResponse(
                    HttpStatus.FORBIDDEN, "TENANT_MISMATCH", ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return buildErrorResponse(
                    HttpStatus.NOT_FOUND, "TRACE_NOT_FOUND", ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            AiRouterTenantUsage usage = routerService.getTenantUsage(principal.tenantId());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contract", R38AiRouterService.CONTRACT_ID);
            payload.put("degradedModeEnabled", routerService.isDegradedMode(principal.tenantId()));
            payload.put("usage", usage);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/degraded-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> setDegradedMode(
            @RequestBody(required = false) DegradedModeRequest body, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(request, null);
            if (body == null) {
                return buildErrorResponse(
                        HttpStatus.BAD_REQUEST,
                        "INVALID_DEGRADED_MODE_REQUEST",
                        "Request body is required",
                        correlationId);
            }
            DegradedModeResponse response =
                    routerService.setDegradedMode(
                            principal.tenantId(),
                            body.enabled(),
                            principal.principalId(),
                            body.reason());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contract", R38AiRouterService.CONTRACT_ID);
            payload.put("degradedMode", response);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    private ResponseEntity<Map<String, Object>> buildDlpBlockedResponse(
            DlpBlockedException ex, String correlationId) {
        AiRoutingTraceRecord blocked = ex.getBlockedTrace();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "DLP_BLOCKED");
        body.put("message", ex.getMessage());
        body.put("retryable", false);
        body.put("degradedFallbackUsed", false);
        body.put("traceId", blocked.id());
        body.put("findingsCount", blocked.dlpFindingsCount());
        body.put("findings", blocked.dlpFindings());
        body.put("routingReceiptHmac", blocked.routingReceiptHmac());
        body.put("auditChecksum", blocked.auditChecksum());
        body.put("eventType", R38AiRouterService.EVENT_TYPE);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(422)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private ResponseEntity<Map<String, Object>> buildErrorResponse(
            HttpStatus status, String code, String message, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", false);
        body.put("degradedFallbackUsed", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        if (request == null) {
            return UUID.randomUUID().toString();
        }
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
