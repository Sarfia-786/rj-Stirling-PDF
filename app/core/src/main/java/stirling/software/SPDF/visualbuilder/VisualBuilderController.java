package stirling.software.SPDF.visualbuilder;

import java.time.Instant;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.ApplyDeltaRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.CompactPipelineRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.CreatePipelineRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.DegradedModeRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.DegradedModeResponse;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineErrorResponse;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineRecord;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineUsageSummary;
import stirling.software.SPDF.visualbuilder.VisualBuilderService.CreatePipelineResult;
import stirling.software.SPDF.visualbuilder.VisualBuilderService.CrossTenantAccessException;
import stirling.software.SPDF.visualbuilder.VisualBuilderService.PipelineConflictException;
import stirling.software.SPDF.visualbuilder.VisualBuilderService.PipelineNotFoundException;

/**
 * Fail-closed REST and SSE controller for Feature R43-F03 (Visual Drag-and-Drop Pipeline Builder).
 * Every endpoint authenticates exclusively via {@link PlatformAuthGuard}.
 */
@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/visual-drag-and-drop-pipeline-builder")
public class VisualBuilderController {

    private final PlatformAuthGuard authGuard;
    private final VisualBuilderService service;

    @Autowired
    public VisualBuilderController(PlatformAuthGuard authGuard, VisualBuilderService service) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.service = Objects.requireNonNull(service, "service must not be null");
    }

    @PostMapping(
            value = "/pipelines",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createPipeline(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreatePipelineRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            CreatePipelineResult result =
                    service.createPipeline(principal.tenantId(), idempotencyKey, body);
            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotency-Replayed", Boolean.toString(result.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.record());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PIPELINE_DAG",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        }
    }

    @GetMapping(value = "/pipelines/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getPipeline(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            PipelineRecord record = service.getPipeline(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CrossTenantAccessException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN,
                    "CROSS_TENANT_FORBIDDEN",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineNotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "PIPELINE_NOT_FOUND",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
    }

    @PatchMapping(
            value = "/pipelines/{id}/deltas",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> applyDeltas(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody ApplyDeltaRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            PipelineRecord updated = service.applyDeltas(principal.tenantId(), id, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CrossTenantAccessException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN,
                    "CROSS_TENANT_FORBIDDEN",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineNotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "PIPELINE_NOT_FOUND",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_DELTA", ex.getMessage(), false, correlationId);
        } catch (PipelineConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), true, correlationId);
        }
    }

    @PostMapping(value = "/pipelines/{id}/compact", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> compactPipeline(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) CompactPipelineRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Long expectedVersion = body == null ? null : body.expectedVersion();
            PipelineRecord compacted =
                    service.compactPipeline(principal.tenantId(), id, expectedVersion);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(compacted);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CrossTenantAccessException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN,
                    "CROSS_TENANT_FORBIDDEN",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineNotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "PIPELINE_NOT_FOUND",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PIPELINE_DAG",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), true, correlationId);
        }
    }

    @DeleteMapping(value = "/pipelines/{id}")
    public ResponseEntity<?> deletePipeline(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            service.deletePipeline(principal.tenantId(), id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CrossTenantAccessException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN,
                    "CROSS_TENANT_FORBIDDEN",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineNotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "PIPELINE_NOT_FOUND",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
    }

    @GetMapping(value = "/pipelines/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamPipeline(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = service.subscribe(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CrossTenantAccessException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN,
                    "CROSS_TENANT_FORBIDDEN",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PipelineNotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "PIPELINE_NOT_FOUND",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            PipelineUsageSummary summary = service.getUsage(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(summary);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/degraded-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> setDegradedMode(
            HttpServletRequest request, @RequestBody DegradedModeRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(request, null);
            if (body == null) {
                return errorResponse(
                        HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "Request body is required",
                        false,
                        correlationId);
            }
            DegradedModeResponse response =
                    service.setDegradedMode(principal.tenantId(), body.enabled());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<?> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<PipelineErrorResponse> handleBadRequest(
            IllegalArgumentException ex, HttpServletRequest request) {
        return errorResponse(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                ex.getMessage(),
                false,
                resolveCorrelationId(request));
    }

    private static ResponseEntity<PipelineErrorResponse> errorResponse(
            HttpStatus status,
            String code,
            String message,
            boolean retryable,
            String correlationId) {
        PipelineErrorResponse payload =
                new PipelineErrorResponse(
                        code, message, retryable, false, correlationId, Instant.now());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        if (request == null) {
            return UUID.randomUUID().toString();
        }
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
