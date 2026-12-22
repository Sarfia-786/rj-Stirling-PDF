package stirling.software.SPDF.airgapped;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedAuditTransition;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedPolicyRecord;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.AirGappedTenantUsage;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.DegradedModeRequest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.LifecycleHookRequest;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PolicyConflictException;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.PolicyNotFoundException;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.ProvisionOutcome;
import stirling.software.SPDF.airgapped.AirGappedKeycloakModels.ProvisionRealmRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

/**
 * Fail-closed REST and SSE controller for Air-Gapped Enterprise Keycloak/ReBAC policy provisioning,
 * lifecycle transitions, audit streaming, usage accounting, and per-tenant degraded-mode control.
 */
@RestController
@RequestMapping(AirGappedKeycloakController.API_BASE)
public class AirGappedKeycloakController {

    static final String API_BASE = "/api/v2/rj_stirling_pdf/air-gapped-enterprise-keycloak-rebac";

    private static final String RUNTIME_STATUS = "MANIFEST_ONLY";

    private final PlatformAuthGuard authGuard;
    private final AirGappedKeycloakService service;

    private final OfflineKeycloakIdentity offlineIdentity;

    @Autowired
    public AirGappedKeycloakController(
            PlatformAuthGuard authGuard,
            AirGappedKeycloakService service,
            OfflineKeycloakIdentity offlineIdentity) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.offlineIdentity = offlineIdentity;
    }

    AirGappedKeycloakController(PlatformAuthGuard authGuard, AirGappedKeycloakService service) {
        this(authGuard, service, null);
    }

    private PlatformAuthPrincipal authorize(
            HttpServletRequest request, String tenant, Set<String> roles, String correlationId) {
        if (offlineIdentity != null && offlineIdentity.enabled()) {
            return offlineIdentity.authenticate(request, tenant, roles, correlationId);
        }
        return authGuard.authenticate(request, tenant, roles);
    }

    @PostMapping(
            value = "/policies",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> provisionPolicy(
            HttpServletRequest request, @RequestBody ProvisionRealmRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            String expectedTenant = body == null ? null : body.tenantId();
            PlatformAuthPrincipal principal =
                    authorize(
                            request, expectedTenant, PlatformAuthGuard.WRITE_ROLES, correlationId);
            ProvisionOutcome outcome =
                    service.provisionPolicy(
                            principal.tenantId(),
                            principal.principalId(),
                            withIdempotencyKey(request, body));
            AirGappedPolicyRecord policy = outcome.policy();

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("policy", policy);
            response.put("replayed", outcome.replayed());
            response.put("eventType", AirGappedKeycloakService.EVENT_TYPE);
            response.put("runtimeStatus", RUNTIME_STATUS);
            response.put("degradedFallbackUsed", policy.degradedFallbackUsed());
            response.put("latencyMs", policy.latencyMs());
            response.put("correlationId", correlationId);

            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (AirGappedKeycloakService.PolicyKeyUnavailableException ex) {
            return buildErrorResponse(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "POLICY_KEY_UNAVAILABLE",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (PolicyConflictException ex) {
            return buildErrorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (IllegalArgumentException ex) {
            return buildErrorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AIRGAPPED_POLICY",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
    }

    private static ProvisionRealmRequest withIdempotencyKey(
            HttpServletRequest request, ProvisionRealmRequest body) {
        if (body == null) {
            throw new IllegalArgumentException("Provision request is required");
        }
        var values = request.getHeaders("Idempotency-Key");
        if (values == null || !values.hasMoreElements()) {
            return body;
        }
        String header = values.nextElement().trim();
        if (values.hasMoreElements() || header.isEmpty() || header.indexOf(',') >= 0) {
            throw new IllegalArgumentException("Supply one nonblank Idempotency-Key header");
        }
        if (body.idempotencyKey() != null
                && !body.idempotencyKey().isBlank()
                && !header.equals(body.idempotencyKey().trim())) {
            throw new IllegalArgumentException("Idempotency-Key header and body disagree");
        }
        return new ProvisionRealmRequest(
                body.tenantId(),
                header,
                body.realmName(),
                body.abiVersion(),
                body.airGappedMode(),
                body.plugins(),
                body.expectedPolicyDigest());
    }

    @GetMapping(value = "/policies/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getPolicy(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authorize(request, null, PlatformAuthGuard.READ_ROLES, correlationId);
            AirGappedPolicyRecord policy = service.getPolicy(principal.tenantId(), id);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("policy", policy);
            response.put("auditChainValid", service.verifyAuditChain(policy));
            response.put("eventType", AirGappedKeycloakService.EVENT_TYPE);
            response.put("runtimeStatus", RUNTIME_STATUS);
            response.put("degradedMode", service.isDegradedMode(principal.tenantId()));
            response.put("correlationId", correlationId);

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (PolicyNotFoundException ex) {
            return buildErrorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        }
    }

    @PatchMapping(
            value = "/policies/{id}/lifecycle",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> transitionLifecycle(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody LifecycleHookRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authorize(request, null, PlatformAuthGuard.WRITE_ROLES, correlationId);
            AirGappedPolicyRecord updated =
                    service.transitionLifecycle(
                            principal.tenantId(), principal.principalId(), id, body);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("policy", updated);
            response.put("eventType", AirGappedKeycloakService.EVENT_TYPE);
            response.put("runtimeStatus", RUNTIME_STATUS);
            response.put("degradedFallbackUsed", updated.degradedFallbackUsed());
            response.put("latencyMs", updated.latencyMs());
            response.put("correlationId", correlationId);

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (AirGappedKeycloakService.PolicyKeyUnavailableException ex) {
            return buildErrorResponse(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "POLICY_KEY_UNAVAILABLE",
                    ex.getMessage(),
                    false,
                    correlationId);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (PolicyNotFoundException ex) {
            return buildErrorResponse(
                    HttpStatus.NOT_FOUND, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (PolicyConflictException ex) {
            return buildErrorResponse(
                    HttpStatus.CONFLICT, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (IllegalArgumentException ex) {
            return buildErrorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_LIFECYCLE_TRANSITION",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
    }

    @DeleteMapping(value = "/policies/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deletePolicy(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authorize(request, null, PlatformAuthGuard.WRITE_ROLES, correlationId);
            boolean deleted = service.deletePolicy(principal.tenantId(), id);
            if (!deleted) {
                return buildErrorResponse(
                        HttpStatus.NOT_FOUND,
                        AirGappedKeycloakRepository.CODE_POLICY_NOT_FOUND,
                        "Policy not found: " + id,
                        false,
                        correlationId);
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("deleted", true);
            response.put("policyId", id);
            response.put("tenantId", principal.tenantId());
            response.put("eventType", AirGappedKeycloakService.EVENT_TYPE);
            response.put("runtimeStatus", RUNTIME_STATUS);
            response.put("correlationId", correlationId);
            response.put("timestamp", Instant.now().toString());

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/policies/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Object> streamPolicyEvents(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authorize(request, null, PlatformAuthGuard.READ_ROLES, correlationId);
            AirGappedPolicyRecord policy = service.getPolicy(principal.tenantId(), id);

            SseEmitter emitter = new SseEmitter(30_000L);
            try {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("policyId", policy.id());
                snapshot.put("runtimeStatus", RUNTIME_STATUS);
                snapshot.put("tenantId", policy.tenantId());
                snapshot.put("state", policy.state());
                snapshot.put("version", policy.version());
                snapshot.put("abiVersion", policy.abiVersion());
                snapshot.put("policyDigest", policy.policyDigest());
                snapshot.put("auditChecksum", policy.auditChecksum());
                snapshot.put("degradedFallbackUsed", policy.degradedFallbackUsed());
                snapshot.put("correlationId", correlationId);

                emitter.send(
                        SseEmitter.event()
                                .id(policy.id() + ":snapshot")
                                .name(AirGappedKeycloakService.EVENT_TYPE)
                                .data(snapshot, MediaType.APPLICATION_JSON));

                for (AirGappedAuditTransition transition : policy.auditTrail()) {
                    emitter.send(
                            SseEmitter.event()
                                    .id(transition.id())
                                    .name(AirGappedKeycloakService.EVENT_TYPE)
                                    .data(transition, MediaType.APPLICATION_JSON));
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
            ResponseEntity<Map<String, Object>> err = authGuard.toErrorResponse(ex, correlationId);
            return ResponseEntity.status(err.getStatusCode())
                    .headers(err.getHeaders())
                    .body(err.getBody());
        } catch (PolicyNotFoundException ex) {
            ResponseEntity<Map<String, Object>> err =
                    buildErrorResponse(
                            HttpStatus.NOT_FOUND,
                            ex.getErrorCode(),
                            ex.getMessage(),
                            false,
                            correlationId);
            return ResponseEntity.status(err.getStatusCode())
                    .headers(err.getHeaders())
                    .body(err.getBody());
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authorize(request, null, PlatformAuthGuard.READ_ROLES, correlationId);
            AirGappedTenantUsage usage = service.getUsage(principal.tenantId());

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("usage", usage);
            response.put(
                    "identityMode",
                    offlineIdentity != null && offlineIdentity.enabled()
                            ? "OFFLINE_KEYCLOAK"
                            : "PLATFORM");
            response.put("runtimeStatus", RUNTIME_STATUS);
            response.put("degradedMode", service.isDegradedMode(principal.tenantId()));
            response.put("correlationId", correlationId);

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/degraded-mode",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> setDegradedMode(
            HttpServletRequest request, @RequestBody DegradedModeRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            String requestedTenant = body == null ? null : body.tenantId();
            PlatformAuthPrincipal principal =
                    authorize(
                            request, requestedTenant, PlatformAuthGuard.ADMIN_ROLES, correlationId);
            boolean enabled = body != null && body.enabled();
            service.setDegradedMode(principal.tenantId(), enabled);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tenantId", principal.tenantId());
            response.put("degradedMode", enabled);
            response.put("updatedBy", principal.principalId());
            response.put("eventType", AirGappedKeycloakService.EVENT_TYPE);
            response.put("runtimeStatus", RUNTIME_STATUS);
            response.put("correlationId", correlationId);
            response.put("timestamp", Instant.now().toString());

            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return buildErrorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_DEGRADED_MODE_REQUEST",
                    ex.getMessage(),
                    false,
                    correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> buildErrorResponse(
            HttpStatus status,
            String code,
            String message,
            boolean retryable,
            String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("degradedFallbackUsed", false);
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
