package stirling.software.SPDF.batchops;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchAuditEntry;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobExecutionResult;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRecord;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.BatchJobRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.ConflictException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.DegradedModeRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.ForbiddenTenantException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.NotFoundException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.QuotaExceededException;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.SealJobRequest;
import stirling.software.SPDF.batchops.BatchWatermarkBatesModels.TenantUsageSnapshot;
import stirling.software.SPDF.batchops.BatchWatermarkBatesService.ArtifactDownload;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/batch-watermarking-bates-merge-engine")
public class BatchWatermarkBatesController {

    private final BatchWatermarkBatesService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public BatchWatermarkBatesController(
            BatchWatermarkBatesService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "/jobs",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createJob(
            @RequestBody(required = false) BatchJobRequest jobRequest, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            BatchJobExecutionResult result =
                    service.executeBatchJob(
                            principal.tenantId(), principal.principalId(), jobRequest);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("job", result.record());
            body.put("replayed", result.replayed());
            body.put("eventType", result.eventType());
            body.put("auditTrail", result.auditTrail());
            body.put("correlationId", correlationId);

            HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Output-SHA256", result.record().outputSha256())
                    .header("X-Output-HMAC", result.record().outputHmac())
                    .header("X-Event-Type", result.eventType())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (QuotaExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    ex.getErrorCode(),
                    ex.getMessage(),
                    correlationId);
        } catch (ForbiddenTenantException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/jobs/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getJob(@PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            BatchJobRecord record = service.getJob(principal.tenantId(), id);
            List<BatchAuditEntry> auditTrail = service.getAuditTrail(principal.tenantId(), id);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("job", record);
            body.put("auditTrail", auditTrail);
            body.put("eventType", BatchWatermarkBatesService.EVENT_TYPE_V1);
            body.put("correlationId", correlationId);

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ForbiddenTenantException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/jobs/{id}/artifact")
    public ResponseEntity<?> getArtifact(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            ArtifactDownload artifact = service.getArtifact(principal.tenantId(), id);
            BatchJobRecord record = artifact.record();
            MediaType contentType =
                    record.degradedFallbackUsed()
                            ? MediaType.APPLICATION_JSON
                            : MediaType.APPLICATION_PDF;
            String ext = record.degradedFallbackUsed() ? ".json" : ".pdf";

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(contentType)
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + record.id() + ext + "\"")
                    .header("X-Output-SHA256", record.outputSha256())
                    .header("X-Output-HMAC", record.outputHmac())
                    .header("X-Event-Type", BatchWatermarkBatesService.EVENT_TYPE_V1)
                    .body(artifact.bytes());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ForbiddenTenantException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @PatchMapping(
            value = "/jobs/{id}/seal",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> sealJob(
            @PathVariable("id") String id,
            @RequestBody(required = false) SealJobRequest sealRequest,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            if (sealRequest == null || sealRequest.expectedVersion() <= 0L) {
                throw new IllegalArgumentException("expectedVersion must be a positive integer");
            }
            BatchJobRecord sealed =
                    service.sealJob(
                            principal.tenantId(),
                            principal.principalId(),
                            id,
                            sealRequest.expectedVersion(),
                            sealRequest.sealReason());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("job", sealed);
            body.put("eventType", BatchWatermarkBatesService.EVENT_TYPE_V1);
            body.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage(), correlationId);
        } catch (ForbiddenTenantException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @DeleteMapping(value = "/jobs/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteJob(@PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted = service.deleteJob(principal.tenantId(), principal.principalId(), id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("deleted", deleted);
            body.put("jobId", id);
            body.put("eventType", BatchWatermarkBatesService.EVENT_TYPE_V1);
            body.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ForbiddenTenantException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/jobs/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamJob(@PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            BatchJobRecord record = service.getJob(principal.tenantId(), id);
            List<BatchAuditEntry> auditTrail = service.getAuditTrail(principal.tenantId(), id);

            SseEmitter emitter = new SseEmitter(30_000L);
            try {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("eventType", BatchWatermarkBatesService.EVENT_TYPE_V1);
                snapshot.put("jobId", record.id());
                snapshot.put("state", record.state());
                snapshot.put("version", record.version());
                snapshot.put("totalPages", record.totalPages());
                snapshot.put("outputSha256", record.outputSha256());
                snapshot.put("degradedFallbackUsed", record.degradedFallbackUsed());
                snapshot.put("auditCount", auditTrail.size());
                snapshot.put("correlationId", correlationId);

                emitter.send(
                        SseEmitter.event()
                                .id(record.id() + "-v" + record.version())
                                .name(BatchWatermarkBatesService.EVENT_TYPE_V1)
                                .data(snapshot, MediaType.APPLICATION_JSON));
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
        } catch (ForbiddenTenantException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            TenantUsageSnapshot snapshot = service.getUsageSnapshot(principal.tenantId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("usage", snapshot);
            body.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/degraded-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> toggleDegradedMode(
            @RequestBody(required = false) DegradedModeRequest degradedRequest,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(request, null);
            if (degradedRequest == null) {
                throw new IllegalArgumentException("Request body must specify enabled flag");
            }
            boolean active =
                    service.setDegradedMode(principal.tenantId(), degradedRequest.enabled());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("degradedModeActive", active);
            body.put("eventType", BatchWatermarkBatesService.EVENT_TYPE_V1);
            body.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage(), correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String code, String message, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", status.is5xxServerError() || status == HttpStatus.TOO_MANY_REQUESTS);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
