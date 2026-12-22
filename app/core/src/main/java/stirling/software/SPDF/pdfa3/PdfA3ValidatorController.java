package stirling.software.SPDF.pdfa3;

import java.io.IOException;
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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.AcknowledgeRequest;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ConflictException;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.DegradedModeRequest;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.NotFoundException;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.TenantUsageSnapshot;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidatePdfA3Request;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationAuditEntry;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationRecord;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

/**
 * Fail-closed REST and SSE controller for Feature R43-F04 (PDF/A-3 Archival & Compliance
 * Validator). All endpoints authenticate exclusively through {@link PlatformAuthGuard}.
 */
@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/pdf-a-3-archival-compliance-validator")
public class PdfA3ValidatorController {

    private final PdfA3ValidatorService validatorService;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public PdfA3ValidatorController(
            PdfA3ValidatorService validatorService, PlatformAuthGuard authGuard) {
        this.validatorService =
                Objects.requireNonNull(validatorService, "validatorService must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "/validations",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createValidation(
            @RequestBody(required = false) ValidatePdfA3Request requestBody,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            ValidationRecord record = validatorService.validate(principal, requestBody);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/validations/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getValidation(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            ValidationRecord record = validatorService.getValidation(principal, id);
            List<ValidationAuditEntry> auditTrail = validatorService.getAuditTrail(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("validation", record);
            payload.put("auditTrail", auditTrail);
            payload.put("auditChainValid", validatorService.verifyAuditChain(auditTrail, record));
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @PatchMapping(
            value = "/validations/{id}/acknowledge",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> acknowledgeValidation(
            @PathVariable("id") String id,
            @RequestBody(required = false) AcknowledgeRequest requestBody,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            if (requestBody == null || requestBody.expectedVersion() == null) {
                return errorResponse(
                        HttpStatus.BAD_REQUEST,
                        "MISSING_EXPECTED_VERSION",
                        "expectedVersion is required for optimistic locking",
                        correlationId);
            }
            ValidationRecord updated =
                    validatorService.acknowledge(
                            principal, id, requestBody.expectedVersion(), requestBody.note());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        } catch (ConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @DeleteMapping(value = "/validations/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteValidation(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            validatorService.deleteValidation(principal, id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", id);
            body.put("deleted", true);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (NotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), correlationId);
        }
    }

    @GetMapping(value = "/validations/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamValidation(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            ValidationRecord record = validatorService.getValidation(principal, id);
            List<ValidationAuditEntry> auditTrail = validatorService.getAuditTrail(principal, id);

            SseEmitter emitter = new SseEmitter(15_000L);
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(record.id())
                                .name(PdfA3ValidatorService.EVENT_TYPE)
                                .data(record, MediaType.APPLICATION_JSON));
                for (ValidationAuditEntry entry : auditTrail) {
                    emitter.send(
                            SseEmitter.event()
                                    .id(entry.auditId())
                                    .name("audit")
                                    .data(entry, MediaType.APPLICATION_JSON));
                }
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
            TenantUsageSnapshot usage = validatorService.getUsage(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(usage);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/degraded-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> setDegradedMode(
            @RequestBody(required = false) DegradedModeRequest requestBody,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(request, null);
            if (requestBody == null) {
                return errorResponse(
                        HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "Request body with boolean 'enabled' field is required",
                        correlationId);
            }
            boolean enabled =
                    validatorService.setDegradedMode(principal.tenantId(), requestBody.enabled());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("degradedModeEnabled", enabled);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String code, String message, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
