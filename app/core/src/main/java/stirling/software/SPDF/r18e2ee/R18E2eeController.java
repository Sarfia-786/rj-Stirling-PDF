package stirling.software.SPDF.r18e2ee;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.CreateVaultEnvelopeRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.E2eeVaultRecord;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RebacCheckRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RebacDecisionResult;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.RotateVaultKeyRequest;
import stirling.software.SPDF.r18e2ee.R18E2eeModels.UsageLedgerRecord;
import stirling.software.SPDF.r18e2ee.R18E2eeRepository.UpsertResult;
import stirling.software.SPDF.r18e2ee.R18E2eeService.RateLimitExceededException;

/** Authenticated REST + SSE controller for R43-F18 R08 Zero-Knowledge E2EE Sensitive Vault Mode. */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r08-zero-knowledge-e2ee-sensitive-vault-mode",
    "/api/v2/rj_stirling_pdf/e2ee-vault"
})
public class R18E2eeController {

    private final PlatformAuthGuard authGuard;
    private final R18E2eeService service;

    @Autowired
    public R18E2eeController(PlatformAuthGuard authGuard, R18E2eeService service) {
        this.authGuard = authGuard;
        this.service = service;
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> storeVault(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateVaultEnvelopeRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            UpsertResult result =
                    service.storeEncryptedVault(
                            principal.tenantId(), principal.principalId(), idempotencyKey, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", result.record());
            payload.put("cloudEvent", service.buildCloudEventEnvelope(result.record()));
            payload.put("idempotentReplay", !result.created());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_ENVELOPE", ex.getMessage(), request);
        } catch (IllegalStateException ex) {
            return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listVaults(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<E2eeVaultRecord> items =
                    service.listVaults(principal.tenantId(), principal.principalId());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", items.size());
            payload.put("items", items);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getVault(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<E2eeVaultRecord> found =
                    service.getVault(id, principal.tenantId(), principal.principalId());
            if (found.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "E2EE vault not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", found.get());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @PatchMapping(
            value = "/{id}/rotate",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> rotateVaultKey(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody RotateVaultKeyRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<E2eeVaultRecord> updated =
                    service.rotateVaultCiphertext(
                            id, principal.tenantId(), principal.principalId(), body);
            if (updated.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "E2EE vault not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", updated.get());
            payload.put("cloudEvent", service.buildCloudEventEnvelope(updated.get()));
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_ENVELOPE", ex.getMessage(), request);
        } catch (IllegalStateException ex) {
            return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @PostMapping(
            value = "/{id}/rebac/check",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> checkRebac(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody RebacCheckRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<RebacDecisionResult> decision =
                    service.evaluateRebac(id, principal.tenantId(), principal.principalId(), body);
            if (decision.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "E2EE vault not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("decision", decision.get());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteVault(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted =
                    service.deleteVault(id, principal.tenantId(), principal.principalId());
            if (!deleted) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "E2EE vault not found", request);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("id", id);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listUsage(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> usage = service.listUsage(principal.tenantId());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", usage.size());
            payload.put("items", usage);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamVaultEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        SseEmitter emitter = new SseEmitter(30_000L);
        try {
            List<E2eeVaultRecord> items =
                    service.listVaults(principal.tenantId(), principal.principalId());
            emitter.send(
                    SseEmitter.event()
                            .name("e2ee-vaults-snapshot")
                            .data(items, MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String code, String message, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", status == HttpStatus.TOO_MANY_REQUESTS);
        body.put("correlationId", request.getHeader("X-Correlation-Id"));
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }
}
