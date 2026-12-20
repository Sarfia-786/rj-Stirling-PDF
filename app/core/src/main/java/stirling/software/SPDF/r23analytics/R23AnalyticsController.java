package stirling.software.SPDF.r23analytics;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.CreateScheduleRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.MintEmbedTokenRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.MintedEmbedToken;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.ReportScheduleRecord;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.UpdateScheduleRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.UsageLedgerRecord;
import stirling.software.SPDF.r23analytics.R23AnalyticsRepository.UpsertResult;
import stirling.software.SPDF.r23analytics.R23AnalyticsService.RateLimitExceededException;

/**
 * Authenticated REST + SSE controller for R43-F23 R37 Embedded Analytics & Executive Dashboards.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r37-embedded-analytics-executive-dashboards",
    "/api/v2/rj_stirling_pdf/analytics-dashboards"
})
public class R23AnalyticsController {

    private final PlatformAuthGuard authGuard;
    private final R23AnalyticsService service;

    @Autowired
    public R23AnalyticsController(PlatformAuthGuard authGuard, R23AnalyticsService service) {
        this.authGuard = authGuard;
        this.service = service;
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> createSchedule(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateScheduleRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            UpsertResult result =
                    service.createSchedule(
                            principal.tenantId(), principal.principalId(), idempotencyKey, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", result.record());
            payload.put("cloudEvent", service.buildCloudEventEnvelope(result.record()));
            payload.put("idempotentReplay", !result.created());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage(), request);
        } catch (IllegalStateException ex) {
            return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @PostMapping(
            value = "/{id}/embed-token",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> mintEmbedToken(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody MintEmbedTokenRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<MintedEmbedToken> token =
                    service.mintEmbedJwt(id, principal.tenantId(), principal.principalId(), body);
            if (token.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Report schedule not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("token", token.get());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listSchedules(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<ReportScheduleRecord> items =
                    service.listSchedules(principal.tenantId(), principal.principalId());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", items.size());
            payload.put("items", items);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getSchedule(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<ReportScheduleRecord> found =
                    service.getSchedule(id, principal.tenantId(), principal.principalId());
            if (found.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Report schedule not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", found.get());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> updateSchedule(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateScheduleRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<ReportScheduleRecord> updated =
                    service.updateSchedule(id, principal.tenantId(), principal.principalId(), body);
            if (updated.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Report schedule not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", updated.get());
            payload.put("cloudEvent", service.buildCloudEventEnvelope(updated.get()));
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage(), request);
        } catch (IllegalStateException ex) {
            return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteSchedule(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted =
                    service.deleteSchedule(id, principal.tenantId(), principal.principalId());
            if (!deleted) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Report schedule not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("id", id);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listUsage(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> usage = service.listUsage(principal.tenantId());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", usage.size());
            payload.put("items", usage);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamScheduleEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        SseEmitter emitter = new SseEmitter(30_000L);
        try {
            List<ReportScheduleRecord> items =
                    service.listSchedules(principal.tenantId(), principal.principalId());
            emitter.send(
                    SseEmitter.event()
                            .name("analytics-schedules-snapshot")
                            .data(items, MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String code, String message, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", status == HttpStatus.TOO_MANY_REQUESTS);
        body.put("correlationId", request.getHeader("X-Correlation-Id"));
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }
}
