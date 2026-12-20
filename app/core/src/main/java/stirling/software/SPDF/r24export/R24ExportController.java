package stirling.software.SPDF.r24export;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r24export.R24ExportModels.CreateExportJobRequest;
import stirling.software.SPDF.r24export.R24ExportModels.CreateJobOutcome;
import stirling.software.SPDF.r24export.R24ExportModels.ExportJobRecord;
import stirling.software.SPDF.r24export.R24ExportModels.UpdateExportStatusRequest;
import stirling.software.SPDF.r24export.R24ExportModels.UsageLedgerRecord;
import stirling.software.SPDF.r24export.R24ExportRepository.IdempotencyConflictException;
import stirling.software.SPDF.r24export.R24ExportRepository.ResourceNotFoundException;
import stirling.software.SPDF.r24export.R24ExportRepository.VersionConflictException;
import stirling.software.SPDF.r24export.R24ExportService.InvalidStateTransitionException;
import stirling.software.SPDF.r24export.R24ExportService.RateLimitExceededException;
import stirling.software.SPDF.r24export.R24ExportService.ValidationException;

/**
 * REST controller for R43-F24 (R01 Deterministic PDF & Branded Report Export). Mapped to both the
 * canonical feature path and the document-exports alias path.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r01-deterministic-pdf-branded-report-export",
    "/api/v2/rj_stirling_pdf/document-exports"
})
public class R24ExportController {

    private final R24ExportService exportService;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R24ExportController(R24ExportService exportService, PlatformAuthGuard authGuard) {
        this.exportService =
                Objects.requireNonNull(exportService, "exportService must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createExportJob(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam,
            @RequestBody CreateExportJobRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, tenantIdParam);
            CreateJobOutcome outcome =
                    exportService.createExportJob(
                            principal.tenantId(),
                            principal.principalId(),
                            principal.correlationId(),
                            idempotencyKeyHeader,
                            body);
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            ResponseEntity.BodyBuilder builder =
                    ResponseEntity.status(status)
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON);
            if (outcome.replayed()) {
                builder.header("X-Idempotent-Replay", "true");
            }
            return builder.body(outcome.job());
        } catch (RuntimeException ex) {
            return handleException(ex, request);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listExportJobs(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantIdParam);
            List<ExportJobRecord> jobs = exportService.listJobs(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(jobs);
        } catch (RuntimeException ex) {
            return handleException(ex, request);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getExportJob(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantIdParam);
            ExportJobRecord job = exportService.getJob(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(job);
        } catch (RuntimeException ex) {
            return handleException(ex, request);
        }
    }

    @PatchMapping(
            value = "/{id}/status",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateExportStatus(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam,
            @RequestBody UpdateExportStatusRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, tenantIdParam);
            ExportJobRecord updated =
                    exportService.updateJobStatus(
                            principal.tenantId(),
                            principal.principalId(),
                            principal.correlationId(),
                            id,
                            body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (RuntimeException ex) {
            return handleException(ex, request);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteExportJob(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, tenantIdParam);
            exportService.deleteJob(
                    principal.tenantId(), principal.principalId(), principal.correlationId(), id);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (RuntimeException ex) {
            return handleException(ex, request);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsageLedger(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantIdParam);
            List<UsageLedgerRecord> usage = exportService.listUsage(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(usage);
        } catch (RuntimeException ex) {
            return handleException(ex, request);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantIdParam) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantIdParam);
        return exportService.subscribeStream(principal.tenantId());
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> onAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(
                ex, request == null ? null : request.getHeader("X-Correlation-Id"));
    }

    @ExceptionHandler(ValidationException.class)
    public ResponseEntity<Map<String, Object>> onValidationException(ValidationException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, Object>> onNotFoundException(ResourceNotFoundException ex) {
        return errorResponse(
                HttpStatus.NOT_FOUND, ResourceNotFoundException.CODE, ex.getMessage(), null);
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<Map<String, Object>> onIdempotencyConflict(
            IdempotencyConflictException ex) {
        return errorResponse(
                HttpStatus.CONFLICT, IdempotencyConflictException.CODE, ex.getMessage(), null);
    }

    @ExceptionHandler(VersionConflictException.class)
    public ResponseEntity<Map<String, Object>> onVersionConflict(VersionConflictException ex) {
        return errorResponse(
                HttpStatus.CONFLICT, VersionConflictException.CODE, ex.getMessage(), null);
    }

    @ExceptionHandler(InvalidStateTransitionException.class)
    public ResponseEntity<Map<String, Object>> onInvalidTransition(
            InvalidStateTransitionException ex) {
        return errorResponse(
                HttpStatus.CONFLICT, InvalidStateTransitionException.CODE, ex.getMessage(), null);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<Map<String, Object>> onRateLimitExceeded(RateLimitExceededException ex) {
        return errorResponse(
                HttpStatus.TOO_MANY_REQUESTS,
                RateLimitExceededException.CODE,
                ex.getMessage(),
                ex.retryAfterSeconds());
    }

    private ResponseEntity<Map<String, Object>> handleException(
            RuntimeException ex, HttpServletRequest request) {
        if (ex instanceof PlatformAuthException authEx) {
            return onAuthException(authEx, request);
        }
        if (ex instanceof ValidationException valEx) {
            return onValidationException(valEx);
        }
        if (ex instanceof ResourceNotFoundException nfEx) {
            return onNotFoundException(nfEx);
        }
        if (ex instanceof IdempotencyConflictException idemEx) {
            return onIdempotencyConflict(idemEx);
        }
        if (ex instanceof VersionConflictException verEx) {
            return onVersionConflict(verEx);
        }
        if (ex instanceof InvalidStateTransitionException stateEx) {
            return onInvalidTransition(stateEx);
        }
        if (ex instanceof RateLimitExceededException rlEx) {
            return onRateLimitExceeded(rlEx);
        }
        throw ex;
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String code, String message, Long retryAfterSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("code", code);
        body.put("message", message);
        body.put("status", status.value());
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
}
