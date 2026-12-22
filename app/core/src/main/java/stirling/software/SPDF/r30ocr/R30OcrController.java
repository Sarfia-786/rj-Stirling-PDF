package stirling.software.SPDF.r30ocr;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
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
import stirling.software.SPDF.r30ocr.R30OcrModels.CreateOcrJobRequest;
import stirling.software.SPDF.r30ocr.R30OcrModels.CreateOcrOutcome;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrJobRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.R30OcrException;
import stirling.software.SPDF.r30ocr.R30OcrModels.UpdateOcrJobRequest;
import stirling.software.SPDF.r30ocr.R30OcrModels.UsageLedgerRecord;

/**
 * REST controller for R43-F30 (R34 Neural OCR &amp; R43 Attachment Ingestion). Enforces fail-closed
 * {@link PlatformAuthGuard}, tenant isolation, RBAC, idempotency, optimistic locking, cascading
 * deletes, immutable usage ledger reads, and CloudEvents 1.0 SSE streaming.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r34-neural-ocr-r43-attachment-ingestion",
    "/api/v2/rj_stirling_pdf/ocr-attachments"
})
public class R30OcrController {

    private final PlatformAuthGuard authGuard;
    private final R30OcrService ocrService;

    @Autowired
    public R30OcrController(PlatformAuthGuard authGuard, R30OcrService ocrService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.ocrService = Objects.requireNonNull(ocrService, "ocrService must not be null");
    }

    @PostMapping("")
    public ResponseEntity<Map<String, Object>> createJob(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateOcrJobRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            String resolvedIdemKey =
                    (idempotencyKey != null && !idempotencyKey.isBlank())
                            ? idempotencyKey
                            : request.getHeader("Idempotency-Key");
            CreateOcrOutcome outcome =
                    ocrService.createJob(
                            principal.tenantId(), principal.principalId(), resolvedIdemKey, body);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("job", outcome.job());
            payload.put("replayed", outcome.replayed());
            payload.put("correlationId", principal.correlationId());
            int status = outcome.replayed() ? 200 : 201;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotency-Replayed", Boolean.toString(outcome.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("")
    public ResponseEntity<Map<String, Object>> listJobs(
            HttpServletRequest request,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<OcrJobRecord> jobs = ocrService.listJobs(principal.tenantId(), limit);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", jobs);
            payload.put("count", jobs.size());
            payload.put("tenantId", principal.tenantId());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getJob(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            OcrJobRecord job = ocrService.getJob(principal.tenantId(), id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("job", job);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updateJob(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateOcrJobRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            OcrJobRecord updated =
                    ocrService.updateJob(principal.tenantId(), principal.principalId(), id, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("job", updated);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteJob(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            ocrService.deleteJob(principal.tenantId(), principal.principalId(), id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("jobId", id);
            payload.put("tenantId", principal.tenantId());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUsage(
            HttpServletRequest request,
            @RequestParam(value = "limit", defaultValue = "200") int limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> entries = ocrService.listUsage(principal.tenantId(), limit);
            long totalBytes = entries.stream().mapToLong(UsageLedgerRecord::sizeBytes).sum();
            long quarantinedCount = entries.stream().filter(UsageLedgerRecord::quarantined).count();

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("entries", entries);
            payload.put("count", entries.size());
            payload.put("totalBytes", totalBytes);
            payload.put("quarantinedCount", quarantinedCount);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = ocrService.subscribe(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R30OcrException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler(R30OcrException.class)
    public ResponseEntity<Map<String, Object>> handleDomainException(
            R30OcrException ex, HttpServletRequest request) {
        return toDomainErrorResponse(ex, resolveCorrelationId(request));
    }

    private ResponseEntity<Map<String, Object>> toDomainErrorResponse(
            R30OcrException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("degradedFallbackUsed", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
