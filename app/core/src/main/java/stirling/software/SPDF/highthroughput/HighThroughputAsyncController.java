package stirling.software.SPDF.highthroughput;

import java.net.URI;
import java.time.Instant;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;

@RestController
@RequestMapping(HighThroughputAsyncController.PATH)
@ConditionalOnProperty(name = "stirling.r43.f01.async-enabled", havingValue = "true")
final class HighThroughputAsyncController {
    static final String PATH =
            "/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar/async-jobs";
    private final HighThroughputAsyncRuntime runtime;
    private final PlatformAuthGuard auth;
    private final HighThroughputJobEvents events;

    HighThroughputAsyncController(
            HighThroughputAsyncRuntime runtime,
            PlatformAuthGuard auth,
            HighThroughputJobEvents events) {
        this.runtime = runtime;
        this.auth = auth;
        this.events = events;
    }

    @PostMapping
    ResponseEntity<?> submit(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) ExecutePipelineRequest body) {
        try {
            var principal = auth.requireWrite(request, null);
            if (key == null || key.isBlank()) {
                return error(400, "INVALID_REQUEST", "Idempotency-Key header is required");
            }
            var job = runtime.submit(principal.tenantId(), key, body);
            return ResponseEntity.accepted()
                    .location(URI.create(request.getContextPath() + PATH + "/" + job.id()))
                    .cacheControl(CacheControl.noStore())
                    .body(JobStatus.from(job));
        } catch (PlatformAuthException ex) {
            return auth.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (HighThroughputJobQueue.ReplayConflict ex) {
            return error(409, "IDEMPOTENCY_CONFLICT", ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return error(400, "INVALID_REQUEST", ex.getMessage());
        }
    }

    @GetMapping("/{id}")
    ResponseEntity<?> status(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            var principal = auth.requireRead(request, null);
            var job = runtime.find(principal.tenantId(), id);
            if (job.isEmpty()) {
                return error(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(JobStatus.from(job.get()));
        } catch (PlatformAuthException ex) {
            return auth.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<?> cancel(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            var principal = auth.requireWrite(request, null);
            var job = runtime.cancelQueued(principal.tenantId(), id);
            if (job.isEmpty()) {
                return error(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            if (job.get().state() != HighThroughputJobQueue.State.CANCELLED) {
                return error(409, "JOB_NOT_QUEUED", "Only queued PDF jobs can be cancelled");
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(JobStatus.from(job.get()));
        } catch (PlatformAuthException ex) {
            return auth.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping("/{id}/events")
    ResponseEntity<?> events(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            var principal = auth.requireRead(request, null);
            var job = runtime.find(principal.tenantId(), id);
            if (job.isEmpty()) {
                return error(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            var emitter = events.subscribe(job.get(), principal.expiresAt());
            if (emitter == null) {
                return ResponseEntity.status(503)
                        .header("Retry-After", "5")
                        .cacheControl(CacheControl.noStore())
                        .body(
                                Map.of(
                                        "code",
                                        "EVENTS_BUSY",
                                        "message",
                                        "Use the job status endpoint"));
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Accel-Buffering", "no")
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return auth.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    record JobStatus(
            String id,
            String state,
            String resultId,
            String errorCode,
            Instant updatedAt,
            int completedSteps,
            int totalSteps) {
        static JobStatus from(HighThroughputJobQueue.Job job) {
            return new JobStatus(
                    job.id(),
                    job.state().name(),
                    job.resultId(),
                    job.errorCode(),
                    job.updatedAt(),
                    job.completedSteps(),
                    job.totalSteps());
        }
    }

    private static ResponseEntity<Map<String, String>> error(
            int status, String code, String message) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("code", code, "message", message));
    }
}
