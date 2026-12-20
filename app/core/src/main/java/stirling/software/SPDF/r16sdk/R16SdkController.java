package stirling.software.SPDF.r16sdk;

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
import stirling.software.SPDF.r16sdk.R16SdkModels.CreateSdkGrantRequest;
import stirling.software.SPDF.r16sdk.R16SdkModels.RevokeSdkGrantRequest;
import stirling.software.SPDF.r16sdk.R16SdkModels.SdkApiKeyGrantRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.SdkGrantIssuanceResult;
import stirling.software.SPDF.r16sdk.R16SdkModels.UsageLedgerRecord;
import stirling.software.SPDF.r16sdk.R16SdkModels.VerifyGrantKeyRequest;
import stirling.software.SPDF.r16sdk.R16SdkService.RateLimitExceededException;

/** Authenticated REST + SSE controller for R43-F16 Frozen v1.0 OpenAPI/gRPC & Typed Client SDKs. */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/frozen-v1-0-openapi-grpc-typed-client-sdks",
    "/api/v2/rj_stirling_pdf/sdk-grants"
})
public class R16SdkController {

    private final PlatformAuthGuard authGuard;
    private final R16SdkService service;

    @Autowired
    public R16SdkController(PlatformAuthGuard authGuard, R16SdkService service) {
        this.authGuard = authGuard;
        this.service = service;
    }

    @GetMapping(value = "/contract", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getContract(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contract", service.getFrozenContract());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        }
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> createGrant(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateSdkGrantRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            SdkGrantIssuanceResult result =
                    service.createGrant(
                            principal.tenantId(), principal.principalId(), idempotencyKey, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("data", result.grant());
            if (result.issuedGrantKeyOnce() != null) {
                payload.put("issuedGrantKeyOnce", result.issuedGrantKeyOnce());
            }
            payload.put("cloudEvent", service.buildCloudEventEnvelope(result.grant()));
            payload.put("idempotentReplay", !result.created());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage(), request);
        } catch (IllegalStateException ex) {
            return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @PostMapping(
            value = "/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> verifyGrantKey(
            HttpServletRequest request, @RequestBody VerifyGrantKeyRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            boolean valid =
                    service.verifyGrantKey(
                            principal.tenantId(),
                            principal.principalId(),
                            body == null ? null : body.rawGrantKey());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("valid", valid);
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

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listGrants(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<SdkApiKeyGrantRecord> items =
                    service.listGrants(principal.tenantId(), principal.principalId());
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
    public ResponseEntity<Map<String, Object>> getGrant(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            Optional<SdkApiKeyGrantRecord> found =
                    service.getGrant(id, principal.tenantId(), principal.principalId());
            if (found.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "SDK grant not found", request);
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
            value = "/{id}/revoke",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> revokeGrant(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody RevokeSdkGrantRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            Optional<SdkApiKeyGrantRecord> updated =
                    service.revokeGrant(id, principal.tenantId(), principal.principalId(), body);
            if (updated.isEmpty()) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "SDK grant not found", request);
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
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage(), request);
        } catch (IllegalStateException ex) {
            return errorResponse(HttpStatus.CONFLICT, ex.getMessage(), ex.getMessage(), request);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMIT_EXCEEDED", ex.getMessage(), request);
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteGrant(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            boolean deleted =
                    service.deleteGrant(id, principal.tenantId(), principal.principalId());
            if (!deleted) {
                return errorResponse(
                        HttpStatus.NOT_FOUND, "NOT_FOUND", "SDK grant not found", request);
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
    public SseEmitter streamGrantEvents(HttpServletRequest request) {
        PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
        SseEmitter emitter = new SseEmitter(30_000L);
        try {
            List<SdkApiKeyGrantRecord> items =
                    service.listGrants(principal.tenantId(), principal.principalId());
            emitter.send(
                    SseEmitter.event()
                            .name("sdk-grants-snapshot")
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
