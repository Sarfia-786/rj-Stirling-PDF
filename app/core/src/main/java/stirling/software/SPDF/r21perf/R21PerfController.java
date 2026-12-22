package stirling.software.SPDF.r21perf;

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
import stirling.software.SPDF.r21perf.R21PerfModels.CreateBenchmarkRequest;
import stirling.software.SPDF.r21perf.R21PerfModels.PerfBenchmarkRecord;
import stirling.software.SPDF.r21perf.R21PerfModels.UpdateBenchmarkRequest;
import stirling.software.SPDF.r21perf.R21PerfModels.UsageLedgerRecord;
import stirling.software.SPDF.r21perf.R21PerfRepository.UpsertResult;
import stirling.software.SPDF.r21perf.R21PerfService.RateLimitExceededException;

/**
 * Authenticated REST + SSE controller for R43-F21 Edge Caching, Streaming & Latency Optimization.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/edge-caching-streaming-latency-optimization",
    "/api/v2/rj_stirling_pdf/perf-cache"
})
public class R21PerfController {

    private final PlatformAuthGuard authGuard;
    private final R21PerfService service;

    @Autowired
    public R21PerfController(PlatformAuthGuard authGuard, R21PerfService service) {
        this.authGuard = authGuard;
        this.service = service;
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> createBenchmark(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateBenchmarkRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            UpsertResult result =
                    service.createBenchmark(
                            principal.tenantId(), principal.principalId(), idempotencyKey, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", result.record());
            payload.put("cloudEvent", service.buildCloudEventEnvelope(result.record()));
            payload.put("idempotentReplay", !result.created());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .cacheControl(CacheControl.noStore())
                    .eTag("\"" + result.record().etagSha256() + "\"")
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

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listBenchmarks(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<PerfBenchmarkRecord> items =
                    service.listBenchmarks(principal.tenantId(), principal.principalId());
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
    public ResponseEntity<Map<String, Object>> getBenchmark(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<PerfBenchmarkRecord> found =
                    service.getBenchmark(id, principal.tenantId(), principal.principalId());
            if (found.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Perf benchmark not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", found.get());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .eTag("\"" + found.get().etagSha256() + "\"")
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
    public ResponseEntity<Map<String, Object>> updateBenchmark(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateBenchmarkRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<PerfBenchmarkRecord> updated =
                    service.updateBenchmark(
                            id, principal.tenantId(), principal.principalId(), body);
            if (updated.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Perf benchmark not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", updated.get());
            payload.put("cloudEvent", service.buildCloudEventEnvelope(updated.get()));
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .eTag("\"" + updated.get().etagSha256() + "\"")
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
    public ResponseEntity<Map<String, Object>> deleteBenchmark(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted =
                    service.deleteBenchmark(id, principal.tenantId(), principal.principalId());
            if (!deleted) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "Perf benchmark not found", request);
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
    public SseEmitter streamPerfEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        SseEmitter emitter = new SseEmitter(30_000L);
        try {
            List<PerfBenchmarkRecord> items =
                    service.listBenchmarks(principal.tenantId(), principal.principalId());
            emitter.send(
                    SseEmitter.event()
                            .name("perf-benchmarks-snapshot")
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
