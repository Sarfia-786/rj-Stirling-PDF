package stirling.software.SPDF.r15cisuite;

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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiQualitySnapshotRecord;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.ConflictException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CreateSnapshotOutcome;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CreateSnapshotRequest;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.NotFoundException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.RateLimitException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UpdateSnapshotRequest;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UsageLedgerRecord;

/**
 * REST and SSE controller for Feature R43-F15 (Automated Contract, Load & Regression CI Suite).
 *
 * <p>Enforces fail-closed {@link PlatformAuthGuard} checks, tenant isolation, input/DAG validation,
 * idempotency, optimistic locking, per-tenant rate limiting, and {@code Cache-Control: no-store} on
 * every endpoint.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/automated-contract-load-regression-ci-suite",
    "/api/v2/rj_stirling_pdf/ci-quality"
})
public class R15CiSuiteController {

    private final PlatformAuthGuard authGuard;
    private final R15CiSuiteService ciSuiteService;

    @Autowired
    public R15CiSuiteController(PlatformAuthGuard authGuard, R15CiSuiteService ciSuiteService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.ciSuiteService =
                Objects.requireNonNull(ciSuiteService, "ciSuiteService must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> createSnapshot(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CreateSnapshotRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            String resolvedIdemKey =
                    (idempotencyKey != null && !idempotencyKey.isBlank())
                            ? idempotencyKey
                            : request.getHeader("Idempotency-Key");
            CreateSnapshotOutcome outcome =
                    ciSuiteService.createSnapshot(principal, resolvedIdemKey, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("snapshot", outcome.snapshot());
            payload.put("replayed", outcome.replayed());
            payload.put("correlationId", correlationId);
            int status = outcome.replayed() ? 200 : 201;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage(), false, correlationId);
        } catch (ConflictException ex) {
            return errorResponse(409, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (RateLimitException ex) {
            return rateLimitResponse(ex, correlationId);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listSnapshots(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<CiQualitySnapshotRecord> snapshots = ciSuiteService.listSnapshots(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("snapshots", snapshots);
            payload.put("count", snapshots.size());
            payload.put(
                    "circuitBreakerOpen",
                    ciSuiteService.isCircuitBreakerOpen(principal.tenantId()));
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RateLimitException ex) {
            return rateLimitResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getSnapshot(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            CiQualitySnapshotRecord snapshot = ciSuiteService.getSnapshot(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("snapshot", snapshot);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage(), false, correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(404, "SNAPSHOT_NOT_FOUND", ex.getMessage(), false, correlationId);
        } catch (RateLimitException ex) {
            return rateLimitResponse(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> updateSnapshot(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) UpdateSnapshotRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            CiQualitySnapshotRecord updated = ciSuiteService.updateSnapshot(principal, id, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("snapshot", updated);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage(), false, correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(404, "SNAPSHOT_NOT_FOUND", ex.getMessage(), false, correlationId);
        } catch (ConflictException ex) {
            return errorResponse(409, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (RateLimitException ex) {
            return rateLimitResponse(ex, correlationId);
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteSnapshot(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            ciSuiteService.deleteSnapshot(principal, id);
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
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage(), false, correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(404, "SNAPSHOT_NOT_FOUND", ex.getMessage(), false, correlationId);
        } catch (RateLimitException ex) {
            return rateLimitResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> usage = ciSuiteService.listUsage(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("usage", usage);
            payload.put("count", usage.size());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (RateLimitException ex) {
            return rateLimitResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Object> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = ciSuiteService.subscribeStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            ResponseEntity<Map<String, Object>> err = authGuard.toErrorResponse(ex, correlationId);
            return ResponseEntity.status(err.getStatusCode())
                    .headers(err.getHeaders())
                    .body(err.getBody());
        } catch (RateLimitException ex) {
            ResponseEntity<Map<String, Object>> err = rateLimitResponse(ex, correlationId);
            return ResponseEntity.status(err.getStatusCode())
                    .headers(err.getHeaders())
                    .body(err.getBody());
        }
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
            int status, String code, String message, boolean retryable, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private ResponseEntity<Map<String, Object>> rateLimitResponse(
            RateLimitException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "RATE_LIMIT_EXCEEDED");
        body.put("message", ex.getMessage());
        body.put("retryable", true);
        body.put("retryAfterSeconds", ex.getRetryAfterSeconds());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(429)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
