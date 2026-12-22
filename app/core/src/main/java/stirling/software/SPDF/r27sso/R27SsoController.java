package stirling.software.SPDF.r27sso;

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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r27sso.R27SsoModels.AuditChainVerification;
import stirling.software.SPDF.r27sso.R27SsoModels.CreateSsoConnectionRequest;
import stirling.software.SPDF.r27sso.R27SsoModels.CreateSsoOutcome;
import stirling.software.SPDF.r27sso.R27SsoModels.ImmutableAuditEntry;
import stirling.software.SPDF.r27sso.R27SsoModels.R27SsoException;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimProvisionRequest;
import stirling.software.SPDF.r27sso.R27SsoModels.ScimUserRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.SsoConnectionRecord;
import stirling.software.SPDF.r27sso.R27SsoModels.UpdateSsoConnectionRequest;

/**
 * REST controller for R43-F27: SSO (SAML/OIDC), SCIM 2.0 user provisioning, SHA-256 hash-chained
 * immutable audit ledger, and CloudEvents 1.0 SSE stream.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/sso-saml-oidc-scim-immutable-audit-log",
    "/api/v2/rj_stirling_pdf/sso-scim"
})
public class R27SsoController {

    private final PlatformAuthGuard authGuard;
    private final R27SsoService ssoService;

    @Autowired
    public R27SsoController(PlatformAuthGuard authGuard, R27SsoService ssoService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.ssoService = Objects.requireNonNull(ssoService, "ssoService must not be null");
    }

    @PostMapping("")
    public ResponseEntity<?> createConnection(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateSsoConnectionRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            String effectiveKey =
                    (idempotencyKey != null && !idempotencyKey.isBlank())
                            ? idempotencyKey
                            : request.getHeader("Idempotency-Key");
            CreateSsoOutcome outcome = ssoService.createConnection(principal, effectiveKey, body);
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("connection", outcome.record());
            payload.put("replayed", outcome.replayed());
            payload.put("correlationId", correlationId);
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("ETag", "\"" + outcome.record().version() + "\"")
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @GetMapping("")
    public ResponseEntity<?> listConnections(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<SsoConnectionRecord> items = ssoService.listConnections(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", items);
            payload.put("count", items.size());
            payload.put("tenantId", principal.tenantId());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getConnection(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SsoConnectionRecord record = ssoService.getConnection(principal, id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("ETag", "\"" + record.version() + "\"")
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<?> updateConnection(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody UpdateSsoConnectionRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            String effectiveIfMatch =
                    (ifMatch != null && !ifMatch.isBlank())
                            ? ifMatch
                            : request.getHeader("If-Match");
            Long headerVersion = parseIfMatchVersion(effectiveIfMatch);
            SsoConnectionRecord updated =
                    ssoService.updateConnection(principal, id, body, headerVersion);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("ETag", "\"" + updated.version() + "\"")
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @PostMapping("/{id}/scim/users")
    public ResponseEntity<?> provisionScimUser(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody ScimProvisionRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            ScimUserRecord provisioned = ssoService.provisionScimUser(principal, id, body);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(provisioned);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteConnection(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            ssoService.deleteConnection(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deleted", true);
            payload.put("id", id);
            payload.put("auditLogPreserved", true);
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @GetMapping("/audit")
    public ResponseEntity<?> listAudit(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<ImmutableAuditEntry> entries = ssoService.listAuditEntries(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("entries", entries);
            payload.put("count", entries.size());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @GetMapping("/audit/verify")
    public ResponseEntity<?> verifyAudit(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            AuditChainVerification verification = ssoService.verifyAuditChain(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(verification);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = ssoService.subscribeSse(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (R27SsoException ex) {
            return toDomainError(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> toDomainError(
            R27SsoException ex, String correlationId) {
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

    private static Long parseIfMatchVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String cleaned = ifMatch.trim();
        if (cleaned.startsWith("W/")) {
            cleaned = cleaned.substring(2).trim();
        }
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        try {
            return Long.parseLong(cleaned);
        } catch (NumberFormatException ex) {
            throw new R27SsoException(
                    400, "INVALID_IF_MATCH", "If-Match header must be a numeric version", false);
        }
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
