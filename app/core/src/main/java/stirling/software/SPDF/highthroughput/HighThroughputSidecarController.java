package stirling.software.SPDF.highthroughput;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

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

import stirling.software.SPDF.highthroughput.HighThroughputModels.CheckpointUpdateRequest;
import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;
import stirling.software.SPDF.highthroughput.HighThroughputModels.SidecarJobRecord;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/high-throughput-50-pdf-ops-grpc-sidecar")
public class HighThroughputSidecarController {

    private final HighThroughputSidecarService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public HighThroughputSidecarController(
            HighThroughputSidecarService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @GetMapping("/catalog")
    public ResponseEntity<?> listCatalog(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(
                            Map.of(
                                    "tenantId", principal.tenantId(),
                                    "count", service.listCatalog().size(),
                                    "operations", service.listCatalog()));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @PostMapping("/jobs")
    public ResponseEntity<?> submitJob(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExecutePipelineRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            SidecarJobRecord record =
                    service.executePipeline(principal.tenantId(), idempotencyKey, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Audit-Checksum", record.auditChecksum())
                    .header("X-Output-HMAC", record.outputHmac())
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (HighThroughputRepository.ConflictException ex) {
            return errorResponse(409, ex.getCode(), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage());
        }
    }

    @GetMapping("/jobs/{id}")
    public ResponseEntity<?> getJob(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<SidecarJobRecord> found = service.getJob(principal.tenantId(), id);
            if (found.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(found.get());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping("/jobs/{id}/artifact")
    public ResponseEntity<?> getJobArtifact(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<SidecarJobRecord> found = service.getJob(principal.tenantId(), id);
            Optional<byte[]> bytes = service.getJobArtifact(principal.tenantId(), id);
            if (found.isEmpty() || bytes.isEmpty()) {
                return errorResponse(
                        404, "NOT_FOUND", "Artifact not found for authenticated tenant");
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_PDF)
                    .header("X-Output-SHA256", found.get().outputSha256())
                    .header("X-Output-HMAC", found.get().outputHmac())
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + id + ".pdf\"")
                    .body(bytes.get());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @PatchMapping("/jobs/{id}/checkpoint")
    public ResponseEntity<?> updateCheckpoint(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) CheckpointUpdateRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<SidecarJobRecord> updated =
                    service.updateCheckpoint(principal.tenantId(), id, body);
            if (updated.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(updated.get());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (HighThroughputRepository.ConflictException ex) {
            return errorResponse(409, ex.getCode(), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage());
        }
    }

    @DeleteMapping("/jobs/{id}")
    public ResponseEntity<?> deleteJob(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted = service.deleteJob(principal.tenantId(), id);
            if (!deleted) {
                return errorResponse(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping(value = "/jobs/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamJob(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<SidecarJobRecord> found = service.getJob(principal.tenantId(), id);
            if (found.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Job not found for authenticated tenant");
            }
            SidecarJobRecord record = found.get();
            SseEmitter emitter = new SseEmitter(5_000L);
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(record.id())
                                .name(HighThroughputSidecarService.EVENT_TYPE)
                                .data(
                                        Map.of(
                                                "jobId", record.id(),
                                                "tenantId", record.tenantId(),
                                                "state", record.state(),
                                                "auditChecksum", record.auditChecksum(),
                                                "degradedFallbackUsed",
                                                        record.degradedFallbackUsed(),
                                                "latencyMs", record.latencyMs())));
                emitter.complete();
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<?> getUsage(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(service.getUsage(principal.tenantId()));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @PostMapping("/degraded-mode")
    public ResponseEntity<?> toggleDegradedMode(
            HttpServletRequest request, @RequestParam("enabled") boolean enabled) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(request, null);
            service.setTenantDegradedMode(principal.tenantId(), enabled);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("tenantId", principal.tenantId(), "degradedModeActive", enabled));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", status >= 500);
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }
}
