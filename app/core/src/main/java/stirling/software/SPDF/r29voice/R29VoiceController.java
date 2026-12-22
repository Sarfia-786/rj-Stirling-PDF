package stirling.software.SPDF.r29voice;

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
import stirling.software.SPDF.r29voice.R29VoiceModels.CreateVoiceJobRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.CreateVoiceOutcome;
import stirling.software.SPDF.r29voice.R29VoiceModels.UpdateVoiceJobRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.UsageLedgerRecord;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceCommandRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceCommandResult;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceJobRecord;
import stirling.software.SPDF.r29voice.R29VoiceRepository.R29VoiceException;

/**
 * REST controller for R43-F29 (R02 Multilingual TTS & R10 Voice Command Mode), enforcing
 * fail-closed {@link PlatformAuthGuard}, validation, idempotency, optimistic locking, per-tenant
 * rate limiting, and {@code Cache-Control: no-store} on every response.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r02-multilingual-tts-r10-voice-command-mode",
    "/api/v2/rj_stirling_pdf/voice-tts"
})
public class R29VoiceController {

    private final R29VoiceService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R29VoiceController(R29VoiceService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping("")
    public ResponseEntity<Map<String, Object>> createJob(
            @RequestBody CreateVoiceJobRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            CreateVoiceOutcome outcome = service.createJob(principal, idempotencyKey, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("job", outcome.job());
            payload.put("replayed", outcome.replayed());
            payload.put("event", outcome.event());
            payload.put("correlationId", principal.correlationId());
            int status = outcome.replayed() ? 200 : 201;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("")
    public ResponseEntity<Map<String, Object>> listJobs(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<VoiceJobRecord> jobs = service.listJobs(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", jobs.size());
            payload.put("items", jobs);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getJob(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            VoiceJobRecord job = service.getJob(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("job", job);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updateJob(
            @PathVariable("id") String id,
            @RequestBody UpdateVoiceJobRequest body,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            VoiceJobRecord updated = service.updateJob(principal, id, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("job", updated);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @PostMapping("/command")
    public ResponseEntity<Map<String, Object>> parseCommand(
            @RequestBody VoiceCommandRequest body, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            VoiceCommandResult result = service.executeVoiceCommand(principal, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("result", result);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteJob(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            service.deleteJob(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("id", id);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> listUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> usage = service.listUsage(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", usage.size());
            payload.put("items", usage);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = service.subscribe(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R29VoiceException ex) {
            return toDomainErrorResponse(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> toDomainErrorResponse(
            R29VoiceException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        if (request == null) {
            return UUID.randomUUID().toString();
        }
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
