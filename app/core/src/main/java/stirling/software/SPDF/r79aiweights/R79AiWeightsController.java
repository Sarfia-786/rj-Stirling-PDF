package stirling.software.SPDF.r79aiweights;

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
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.CreateModelResearchRequest;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.CreateModelResearchResult;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.DomainException;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelResearchRecord;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelUsageEvent;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.StatusTransitionRequest;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.UpdateModelResearchRequest;

/** REST controller for R43-F79 Open-Weight AI Model Research. */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/open-weight-ai-model-research",
    "/api/v2/rj_stirling_pdf/ai-model-research"
})
public class R79AiWeightsController {

    private final R79AiWeightsService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R79AiWeightsController(R79AiWeightsService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> create(
            HttpServletRequest request, @RequestBody CreateModelResearchRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String idempotencyKeyHeader = request.getHeader("Idempotency-Key");
            CreateModelResearchResult result =
                    service.create(principal, idempotencyKeyHeader, body, correlationId);
            HttpStatus status = result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", result.record());
            payload.put("idempotentReplay", result.idempotentReplay());
            payload.put("correlationId", correlationId);
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> list(
            HttpServletRequest request,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "taskDomain", required = false) String taskDomain,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<ModelResearchRecord> items =
                    service.list(principal, status, taskDomain, limit, offset);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", items);
            payload.put("count", items.size());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getById(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            ModelResearchRecord record = service.getById(principal, id, correlationId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", record);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping(
            path = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> update(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateModelResearchRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            ModelResearchRecord updated = service.update(principal, id, body, correlationId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", updated);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            path = "/{id}/status",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> transitionStatus(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody StatusTransitionRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            ModelResearchRecord updated =
                    service.transitionStatus(principal, id, body, correlationId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", updated);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(path = "/{id}/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(name = "limit", required = false) Integer limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<ModelUsageEvent> events = service.listUsage(principal, id, limit);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", events);
            payload.put("count", events.size());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> delete(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.delete(principal, id, correlationId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("id", id);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (DomainException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> toDomainErrorResponse(
            DomainException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", false);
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
