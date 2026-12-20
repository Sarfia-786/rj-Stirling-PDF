package stirling.software.SPDF.r19onboarding;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.AdvanceStageRequest;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.CreateOnboardingRequest;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingEventRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingProgressRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.UsageLedgerRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingRepository.IdempotencyConflictException;
import stirling.software.SPDF.r19onboarding.R19OnboardingRepository.VersionConflictException;
import stirling.software.SPDF.r19onboarding.R19OnboardingService.CreateOutcome;
import stirling.software.SPDF.r19onboarding.R19OnboardingService.RateLimitExceededException;
import stirling.software.SPDF.r19onboarding.R19OnboardingService.StageOutcome;

/**
 * REST controller for R43-F19 (Zero-Friction Importer & Interactive Templates).
 *
 * <p>Enforces fail-closed {@link PlatformAuthGuard}, idempotency, Kahn DAG validation, progressive
 * disclosure stage transitions, optimistic locking, per-tenant adaptive rate limiting, and {@code
 * Cache-Control: no-store} on all responses.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/zero-friction-importer-interactive-templates",
    "/api/v2/rj_stirling_pdf/onboarding-templates"
})
public class R19OnboardingController {

    private final PlatformAuthGuard authGuard;
    private final R19OnboardingService service;

    @Autowired
    public R19OnboardingController(PlatformAuthGuard authGuard, R19OnboardingService service) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.service = Objects.requireNonNull(service, "service must not be null");
    }

    @PostMapping("")
    public ResponseEntity<Map<String, Object>> createOnboarding(
            HttpServletRequest request,
            @RequestBody(required = false) CreateOnboardingRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            String idempotencyKey = resolveIdempotencyKey(request);
            CreateOutcome outcome = service.createOnboarding(principal, idempotencyKey, body);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("record", outcome.record());
            payload.put("replayed", outcome.replayed());
            payload.put("latencyMs", outcome.latencyMs());
            if (outcome.event() != null) {
                payload.put("event", outcome.event());
            }
            payload.put("correlationId", principal.correlationId());

            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return noStoreJson(status, payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping("")
    public ResponseEntity<Map<String, Object>> listOnboarding(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<OnboardingProgressRecord> items = service.listOnboarding(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("items", items);
            payload.put("count", items.size());
            payload.put("correlationId", principal.correlationId());
            return noStoreJson(HttpStatus.OK, payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getOnboarding(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<OnboardingProgressRecord> recordOpt = service.getOnboarding(principal, id);
            if (recordOpt.isEmpty()) {
                return errorJson(
                        HttpStatus.NOT_FOUND,
                        "NOT_FOUND",
                        "Onboarding session not found for tenant",
                        false,
                        principal.correlationId());
            }
            List<OnboardingEventRecord> events = service.getOnboardingEvents(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("record", recordOpt.get());
            payload.put("events", events);
            payload.put("correlationId", principal.correlationId());
            return noStoreJson(HttpStatus.OK, payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @PatchMapping("/{id}/stage")
    public ResponseEntity<Map<String, Object>> advanceStage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) AdvanceStageRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<StageOutcome> outcomeOpt = service.advanceStage(principal, id, body);
            if (outcomeOpt.isEmpty()) {
                return errorJson(
                        HttpStatus.NOT_FOUND,
                        "NOT_FOUND",
                        "Onboarding session not found for tenant",
                        false,
                        principal.correlationId());
            }
            StageOutcome outcome = outcomeOpt.get();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("record", outcome.record());
            payload.put("event", outcome.event());
            payload.put("latencyMs", outcome.latencyMs());
            payload.put("correlationId", principal.correlationId());
            return noStoreJson(HttpStatus.OK, payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteOnboarding(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted = service.deleteOnboarding(principal, id);
            if (!deleted) {
                return errorJson(
                        HttpStatus.NOT_FOUND,
                        "NOT_FOUND",
                        "Onboarding session not found for tenant",
                        false,
                        principal.correlationId());
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("id", id);
            payload.put("tenantId", principal.tenantId());
            payload.put("correlationId", principal.correlationId());
            return noStoreJson(HttpStatus.OK, payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> entries = service.listUsage(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("entries", entries);
            payload.put("count", entries.size());
            payload.put("correlationId", principal.correlationId());
            return noStoreJson(HttpStatus.OK, payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = service.subscribeStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> handleException(
            RuntimeException ex, String correlationId) {
        if (ex instanceof PlatformAuthException authEx) {
            return authGuard.toErrorResponse(authEx, correlationId);
        }
        if (ex instanceof RateLimitExceededException rateEx) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", "RATE_LIMIT_EXCEEDED");
            body.put("message", rateEx.getMessage());
            body.put("retryable", true);
            body.put("retryAfterSeconds", rateEx.getRetryAfterSeconds());
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .cacheControl(CacheControl.noStore())
                    .header("Retry-After", String.valueOf(rateEx.getRetryAfterSeconds()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        }
        if (ex instanceof IdempotencyConflictException) {
            return errorJson(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_CONFLICT",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
        if (ex instanceof VersionConflictException) {
            return errorJson(
                    HttpStatus.CONFLICT, "VERSION_CONFLICT", ex.getMessage(), true, correlationId);
        }
        if (ex instanceof IllegalStateException) {
            String code =
                    ex.getMessage() != null && ex.getMessage().contains("INVALID_STAGE_TRANSITION")
                            ? "INVALID_STAGE_TRANSITION"
                            : "STATE_CONFLICT";
            return errorJson(HttpStatus.CONFLICT, code, ex.getMessage(), false, correlationId);
        }
        if (ex instanceof IllegalArgumentException) {
            return errorJson(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_ERROR",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
        return errorJson(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Unexpected server error processing onboarding request",
                true,
                correlationId);
    }

    private static ResponseEntity<Map<String, Object>> noStoreJson(
            HttpStatus status, Map<String, Object> body) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static ResponseEntity<Map<String, Object>> errorJson(
            HttpStatus status,
            String code,
            String message,
            boolean retryable,
            String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return noStoreJson(status, body);
    }

    private static String resolveIdempotencyKey(HttpServletRequest request) {
        String key = request.getHeader("Idempotency-Key");
        if (key == null || key.isBlank()) {
            key = request.getHeader("X-Idempotency-Key");
        }
        return key;
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
