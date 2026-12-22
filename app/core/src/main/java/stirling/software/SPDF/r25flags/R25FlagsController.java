package stirling.software.SPDF.r25flags;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r25flags.R25FlagsModels.CreateFlagOutcome;
import stirling.software.SPDF.r25flags.R25FlagsModels.CreateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.EvaluateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.FeatureFlagRecord;
import stirling.software.SPDF.r25flags.R25FlagsModels.FlagEvaluationResult;
import stirling.software.SPDF.r25flags.R25FlagsModels.UpdateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.UsageLedgerRecord;

/**
 * REST API controller for R43-F25 (R16 Feature Flags & Controlled Rollout SDK).
 *
 * <p>Mounted on both the canonical roadmap slug and the short feature-flags alias, enforcing
 * fail-closed {@link PlatformAuthGuard} authentication, RBAC, tenant isolation, optimistic locking,
 * idempotency, per-tenant rate limiting, and {@code Cache-Control: no-store}.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r16-feature-flags-controlled-rollout-sdk",
    "/api/v2/rj_stirling_pdf/feature-flags"
})
public class R25FlagsController {

    private final PlatformAuthGuard authGuard;
    private final R25FlagsService flagsService;

    @Autowired
    public R25FlagsController(PlatformAuthGuard authGuard, R25FlagsService flagsService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.flagsService = Objects.requireNonNull(flagsService, "flagsService must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createFlag(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateFlagRequest body) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
                    String effectiveIdemKey =
                            (idempotencyKey != null && !idempotencyKey.isBlank())
                                    ? idempotencyKey
                                    : request.getHeader("Idempotency-Key");
                    CreateFlagOutcome outcome =
                            flagsService.createFlag(principal, effectiveIdemKey, body);
                    HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
                    return ResponseEntity.status(status)
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(outcome.flag());
                });
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listFlags(HttpServletRequest request) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
                    List<FeatureFlagRecord> flags = flagsService.listFlags(principal);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(flags);
                });
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getFlag(HttpServletRequest request, @PathVariable("id") String id) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
                    FeatureFlagRecord flag = flagsService.getFlag(principal, id);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(flag);
                });
    }

    @PatchMapping(
            value = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateFlag(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateFlagRequest body) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
                    FeatureFlagRecord updated = flagsService.updateFlag(principal, id, body);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(updated);
                });
    }

    @PostMapping(
            value = "/{id}/evaluate",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> evaluateFlag(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody EvaluateFlagRequest body) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
                    FlagEvaluationResult evaluation =
                            flagsService.evaluateFlag(principal, id, body);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(evaluation);
                });
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteFlag(HttpServletRequest request, @PathVariable("id") String id) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
                    flagsService.deleteFlag(principal, id);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("deleted", true);
                    body.put("id", id);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body);
                });
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(HttpServletRequest request) {
        return executeGuarded(
                request,
                () -> {
                    PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
                    List<UsageLedgerRecord> usage = flagsService.listUsage(principal);
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(usage);
                });
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request, HttpServletResponse response) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        if (response != null) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        return flagsService.subscribe(principal);
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler(R25FlagsService.RateLimitExceededException.class)
    public ResponseEntity<Map<String, Object>> handleRateLimitException(
            R25FlagsService.RateLimitExceededException ex, HttpServletRequest request) {
        return errorResponse(
                HttpStatus.TOO_MANY_REQUESTS,
                "RATE_LIMIT_EXCEEDED",
                ex.getMessage(),
                true,
                resolveCorrelationId(request),
                ex.getRetryAfterSeconds());
    }

    private ResponseEntity<?> executeGuarded(
            HttpServletRequest request, Supplier<ResponseEntity<?>> action) {
        String correlationId = resolveCorrelationId(request);
        try {
            return action.get();
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R25FlagsService.ValidationException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_ERROR",
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        } catch (R25FlagsService.TenantAccessDeniedException ex) {
            return errorResponse(
                    HttpStatus.FORBIDDEN,
                    PlatformAuthGuard.CODE_TENANT_MISMATCH,
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        } catch (R25FlagsService.FlagNotFoundException ex) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "FLAG_NOT_FOUND",
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        } catch (R25FlagsRepository.IdempotencyConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_CONFLICT",
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        } catch (R25FlagsRepository.VersionConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT,
                    "VERSION_CONFLICT",
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        } catch (R25FlagsRepository.DuplicateFlagKeyException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT,
                    "FLAG_KEY_CONFLICT",
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        } catch (R25FlagsService.RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    true,
                    correlationId,
                    ex.getRetryAfterSeconds());
        }
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status,
            String code,
            String message,
            boolean retryable,
            String correlationId,
            Long retryAfterSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("correlationId", correlationId);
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

    private static String resolveCorrelationId(HttpServletRequest request) {
        if (request == null) {
            return UUID.randomUUID().toString();
        }
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
