package stirling.software.SPDF.r20billing;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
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
import stirling.software.SPDF.r20billing.R20BillingModels.BillingEntitlementRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.CreateEntitlementOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.CreateEntitlementRequest;
import stirling.software.SPDF.r20billing.R20BillingModels.MeterUsageOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.RecordMeterUsageRequest;
import stirling.software.SPDF.r20billing.R20BillingModels.UsageLedgerRecord;
import stirling.software.SPDF.r20billing.R20BillingModels.WebhookVerificationOutcome;
import stirling.software.SPDF.r20billing.R20BillingModels.WebhookVerifyRequest;

/** REST controller for R43-F20 Stripe/Usage Metering &amp; Self-Serve Billing. */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/stripe-usage-metering-self-serve-billing",
    "/api/v2/rj_stirling_pdf/billing-entitlements"
})
public class R20BillingController {

    private final R20BillingService billingService;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R20BillingController(R20BillingService billingService, PlatformAuthGuard authGuard) {
        this.billingService =
                Objects.requireNonNull(billingService, "billingService must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> createEntitlement(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateEntitlementRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            CreateEntitlementOutcome outcome =
                    billingService.createEntitlement(principal, body, idempotencyKey);
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("entitlement", outcome.record());
            response.put("replayed", outcome.replayed());
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listEntitlements(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<BillingEntitlementRecord> items = billingService.listEntitlements(principal);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("items", items);
            response.put("count", items.size());
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getEntitlement(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Map<String, Object> details = billingService.getEntitlementDetails(principal, id);
            details.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(details);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/{id}/meter",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> recordMeterUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody RecordMeterUsageRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            MeterUsageOutcome outcome = billingService.recordMeterUsage(principal, id, body);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("entitlement", outcome.entitlement());
            response.put("meterEvent", outcome.meterEvent());
            response.put("windowedTotals", outcome.windowedTotals());
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/webhooks/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> verifyWebhook(
            HttpServletRequest request, @RequestBody WebhookVerifyRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            WebhookVerificationOutcome outcome =
                    billingService.verifyStripeWebhook(principal, body);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("valid", outcome.valid());
            response.put("timestampEpochSeconds", outcome.timestampEpochSeconds());
            response.put("reason", outcome.reason());
            response.put("correlationId", outcome.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteEntitlement(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            billingService.deleteEntitlement(principal, id);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("deleted", true);
            response.put("entitlementId", id);
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listUsageLedger(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> ledger = billingService.listUsageLedger(principal);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("items", ledger);
            response.put("count", ledger.size());
            response.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        return billingService.openStream(principal);
    }

    @ExceptionHandler(PlatformAuthException.class)
    public ResponseEntity<Map<String, Object>> onAuthException(
            PlatformAuthException ex, HttpServletRequest request) {
        return authGuard.toErrorResponse(ex, resolveCorrelationId(request));
    }

    @ExceptionHandler(R20BillingService.RateLimitExceededException.class)
    public ResponseEntity<Map<String, Object>> onRateLimit(
            R20BillingService.RateLimitExceededException ex, HttpServletRequest request) {
        return errorResponse(
                HttpStatus.TOO_MANY_REQUESTS,
                "RATE_LIMIT_EXCEEDED",
                ex.getMessage(),
                true,
                resolveCorrelationId(request),
                ex.getRetryAfterSeconds());
    }

    @ExceptionHandler(R20BillingService.CircuitBreakerOpenException.class)
    public ResponseEntity<Map<String, Object>> onCircuitBreaker(
            R20BillingService.CircuitBreakerOpenException ex, HttpServletRequest request) {
        return errorResponse(
                HttpStatus.SERVICE_UNAVAILABLE,
                "CIRCUIT_BREAKER_OPEN",
                ex.getMessage(),
                true,
                resolveCorrelationId(request),
                ex.getRetryAfterSeconds());
    }

    private ResponseEntity<Map<String, Object>> handleException(
            RuntimeException ex, String correlationId) {
        if (ex instanceof PlatformAuthException authEx) {
            return authGuard.toErrorResponse(authEx, correlationId);
        }
        if (ex instanceof R20BillingService.RateLimitExceededException rateEx) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    rateEx.getMessage(),
                    true,
                    correlationId,
                    rateEx.getRetryAfterSeconds());
        }
        if (ex instanceof R20BillingService.CircuitBreakerOpenException cbEx) {
            return errorResponse(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "CIRCUIT_BREAKER_OPEN",
                    cbEx.getMessage(),
                    true,
                    correlationId,
                    cbEx.getRetryAfterSeconds());
        }
        if (ex instanceof IllegalArgumentException argEx) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    argEx.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof NoSuchElementException notFoundEx) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    "NOT_FOUND",
                    notFoundEx.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof R20BillingRepository.IdempotencyConflictException idemEx) {
            return errorResponse(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_CONFLICT",
                    idemEx.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof R20BillingRepository.VersionConflictException verEx) {
            return errorResponse(
                    HttpStatus.CONFLICT,
                    "VERSION_CONFLICT",
                    verEx.getMessage(),
                    true,
                    correlationId,
                    null);
        }
        if (ex instanceof IllegalStateException stateEx) {
            String msg = stateEx.getMessage() == null ? "CONFLICT" : stateEx.getMessage();
            String code = msg.startsWith("QUOTA_EXCEEDED") ? "QUOTA_EXCEEDED" : "CONFLICT";
            return errorResponse(HttpStatus.CONFLICT, code, msg, false, correlationId, null);
        }
        return errorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Unexpected billing processing error",
                true,
                correlationId,
                null);
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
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
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            builder.header("Retry-After", String.valueOf(retryAfterSeconds));
        }
        return builder.body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
