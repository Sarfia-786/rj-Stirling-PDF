package stirling.software.SPDF.r34ocr;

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

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactRequest;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactionRecord;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.SealRedactionRequest;

@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/r34-neural-ocr-permanent-pii-redaction")
public class R34OcrRedactionController {

    private final R34OcrRedactionService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R34OcrRedactionController(R34OcrRedactionService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping("/redactions")
    public ResponseEntity<?> submitRedaction(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) OcrRedactRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            OcrRedactionRecord record = service.redact(principal.tenantId(), idempotencyKey, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Audit-Checksum", record.auditChecksum())
                    .header("X-Output-HMAC", record.outputHmac())
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (R34OcrRedactionRepository.ConflictException ex) {
            return errorResponse(409, ex.getCode(), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage());
        }
    }

    @GetMapping("/redactions/{id}")
    public ResponseEntity<?> getRedaction(HttpServletRequest request, @PathVariable String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<OcrRedactionRecord> found = service.getRecord(principal.tenantId(), id);
            if (found.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Redaction record not found for tenant");
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(found.get());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping("/redactions/{id}/artifact")
    public ResponseEntity<?> getScrubbedArtifact(
            HttpServletRequest request, @PathVariable String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<OcrRedactionRecord> found = service.getRecord(principal.tenantId(), id);
            Optional<byte[]> pdf = service.getScrubbedPdf(principal.tenantId(), id);
            if (found.isEmpty() || pdf.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Scrubbed PDF artifact not found");
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_PDF)
                    .header("X-Output-SHA256", found.get().redactedTextSha256())
                    .header("X-Output-HMAC", found.get().outputHmac())
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + id + "-redacted.pdf\"")
                    .body(pdf.get());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @PatchMapping("/redactions/{id}/seal")
    public ResponseEntity<?> sealRedaction(
            HttpServletRequest request,
            @PathVariable String id,
            @RequestBody(required = false) SealRedactionRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<OcrRedactionRecord> updated =
                    service.sealRecord(principal.tenantId(), id, body);
            if (updated.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Redaction record not found for tenant");
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(updated.get());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (R34OcrRedactionRepository.ConflictException ex) {
            return errorResponse(409, ex.getCode(), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_REQUEST", ex.getMessage());
        }
    }

    @DeleteMapping("/redactions/{id}")
    public ResponseEntity<?> deleteRedaction(HttpServletRequest request, @PathVariable String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            if (!service.deleteRecord(principal.tenantId(), id)) {
                return errorResponse(404, "NOT_FOUND", "Redaction record not found for tenant");
            }
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping(value = "/redactions/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamRedaction(HttpServletRequest request, @PathVariable String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<OcrRedactionRecord> found = service.getRecord(principal.tenantId(), id);
            if (found.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Redaction record not found for tenant");
            }
            OcrRedactionRecord rec = found.get();
            SseEmitter emitter = new SseEmitter(5_000L);
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(rec.id())
                                .name(R34OcrRedactionService.EVENT_TYPE)
                                .data(
                                        Map.of(
                                                "recordId", rec.id(),
                                                "tenantId", rec.tenantId(),
                                                "state", rec.state(),
                                                "piiEntitiesRedacted", rec.piiEntitiesRedacted(),
                                                "auditChecksum", rec.auditChecksum(),
                                                "latencyMs", rec.latencyMs())));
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
