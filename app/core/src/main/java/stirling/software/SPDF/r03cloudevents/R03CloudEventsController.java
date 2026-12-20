package stirling.software.SPDF.r03cloudevents;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.CircuitBreakerState;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DeliveryAttemptRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DispatchOutcome;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.DispatchUpdateRequest;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.EnqueueOutcome;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.EnqueueRequest;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.OutboxEventRecord;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.OutboxSummary;
import stirling.software.SPDF.r03cloudevents.R03CloudEventsModels.UsageLedgerRecord;

/**
 * REST and SSE controller for R43-F13 (R03 CloudEvents & Durable Workflow Bridge).
 *
 * <p>Enforces fail-closed {@link PlatformAuthGuard} checks, input validation, optimistic locking,
 * per-tenant circuit breaking, rate limiting, and {@code Cache-Control: no-store} on every route.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r03-cloudevents-durable-workflow-bridge",
    "/api/v2/rj_stirling_pdf/cloudevents-outbox"
})
public class R03CloudEventsController {

    public static final String SIGNATURE_HEADER = "X-CloudEvents-Signature";

    private final PlatformAuthGuard authGuard;
    private final R03CloudEventsService service;

    @Autowired
    public R03CloudEventsController(PlatformAuthGuard authGuard, R03CloudEventsService service) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.service = Objects.requireNonNull(service, "service must not be null");
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> enqueue(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) EnqueueRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            EnqueueOutcome outcome = service.enqueue(principal, body, idempotencyKey);
            OutboxEventRecord event = outcome.event();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("id", event.id());
            response.put("idempotentReplay", outcome.idempotentReplay());
            response.put("event", event);
            response.put("cloudEvent", service.toCloudEventEnvelope(event));
            response.put("correlationId", correlationId);
            int status = outcome.idempotentReplay() ? 200 : 201;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header(SIGNATURE_HEADER, event.hmacSignature())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantId);
            List<OutboxEventRecord> events = service.listByTenant(principal);
            OutboxSummary summary = service.summarizeTenant(principal.tenantId(), events);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tenantId", principal.tenantId());
            response.put("events", events);
            response.put("summary", summary);
            response.put("correlationId", correlationId);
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

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getById(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            OutboxEventRecord event = service.getById(principal, id);
            List<DeliveryAttemptRecord> deliveries = service.listDeliveries(principal, id);
            CircuitBreakerState circuit =
                    service.getCircuitState(principal.tenantId(), event.targetUrl());
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("event", event);
            response.put("cloudEvent", service.toCloudEventEnvelope(event));
            response.put("deliveries", deliveries);
            response.put("circuit", circuit);
            response.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(SIGNATURE_HEADER, event.hmacSignature())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Map<String, Object>> recordDeliveryOutcome(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) DispatchUpdateRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            DispatchOutcome outcome = service.recordDeliveryOutcome(principal, id, body);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("event", outcome.event());
            response.put("delivery", outcome.delivery());
            response.put("circuit", outcome.circuit());
            response.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(SIGNATURE_HEADER, outcome.event().hmacSignature())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    @PostMapping("/{id}/verify")
    public ResponseEntity<Map<String, Object>> verifySignature(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(value = SIGNATURE_HEADER, required = false) String headerSignature,
            @RequestBody(required = false) Map<String, Object> body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            String providedSignature = headerSignature;
            if ((providedSignature == null || providedSignature.isBlank())
                    && body != null
                    && body.get("signature") instanceof String sigStr) {
                providedSignature = sigStr;
            }
            boolean valid = service.verifyEventById(principal, id, providedSignature);
            OutboxEventRecord event = service.getById(principal, id);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("eventId", event.id());
            response.put("valid", valid);
            response.put("algorithm", "HMAC-SHA256");
            response.put("payloadSha256", event.payloadSha256());
            response.put("correlationId", correlationId);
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

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteEvent(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            service.deleteEvent(principal, id);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("deleted", true);
            response.put("id", id);
            response.put("correlationId", correlationId);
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

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantId);
            List<UsageLedgerRecord> records = service.listUsage(principal);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tenantId", principal.tenantId());
            response.put("count", records.size());
            response.put("records", records);
            response.put("correlationId", correlationId);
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

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> stream(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = service.subscribeStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RuntimeException ex) {
            return mapDomainException(ex, correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> mapDomainException(
            RuntimeException ex, String correlationId) {
        if (ex instanceof R03CloudEventsService.ValidationException) {
            return errorResponse(
                    400, "INVALID_REQUEST", ex.getMessage(), false, correlationId, null);
        }
        if (ex instanceof R03CloudEventsService.NotFoundException) {
            return errorResponse(404, "NOT_FOUND", ex.getMessage(), false, correlationId, null);
        }
        if (ex instanceof R03CloudEventsService.ConflictException conflict) {
            return errorResponse(
                    409,
                    conflict.getErrorCode(),
                    conflict.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof R03CloudEventsService.RateLimitExceededException rateEx) {
            return errorResponse(
                    429,
                    "RATE_LIMIT_EXCEEDED",
                    rateEx.getMessage(),
                    true,
                    correlationId,
                    rateEx.getRetryAfterSeconds());
        }
        throw ex;
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            int status,
            String code,
            String message,
            boolean retryable,
            String correlationId,
            Long retryAfterSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        ResponseEntity.BodyBuilder builder =
                ResponseEntity.status(status)
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON);
        if (retryAfterSeconds != null) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        }
        return builder.body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
