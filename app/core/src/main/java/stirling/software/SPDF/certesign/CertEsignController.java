package stirling.software.SPDF.certesign;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.certesign.CertEsignModels.CertEsignRecord;
import stirling.software.SPDF.certesign.CertEsignModels.CertEsignTenantUsage;
import stirling.software.SPDF.certesign.CertEsignModels.FederatedQueryRequest;
import stirling.software.SPDF.certesign.CertEsignModels.RankedEnvelopeHit;
import stirling.software.SPDF.certesign.CertEsignModels.SignEnvelopeRequest;
import stirling.software.SPDF.certesign.CertEsignModels.UpdateEnvelopeStateRequest;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/cryptographic-cert-r33-e-sign-bridge")
public class CertEsignController {

    private final CertEsignService service;
    private final PlatformAuthGuard authGuard;
    private final ObjectMapper objectMapper;

    @Autowired
    public CertEsignController(
            CertEsignService service, PlatformAuthGuard authGuard, ObjectMapper objectMapper) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @PostMapping(
            value = "/envelopes",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> signEnvelope(
            HttpServletRequest httpRequest,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) SignEnvelopeRequest request) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(httpRequest, null);
            CertEsignRecord record =
                    service.signEnvelope(principal.tenantId(), idempotencyKey, request);
            return ResponseEntity.status(201)
                    .cacheControl(CacheControl.noStore())
                    .body(envelopeResponse(record, correlationId));
        } catch (CertEsignService.SigningUnavailableException ex) {
            return errorResponse(
                    503, "SIGNING_PROVIDER_UNAVAILABLE", ex.getMessage(), false, correlationId);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CertEsignRepository.ConflictException ex) {
            return errorResponse(409, ex.getCode(), ex.getMessage(), false, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_INPUT", ex.getMessage(), false, correlationId);
        }
    }

    @GetMapping(value = "/envelopes/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getEnvelope(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            Optional<CertEsignRecord> record = service.getEnvelope(principal.tenantId(), id);
            if (record.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Envelope not found", false, correlationId);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(envelopeResponse(record.get(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/envelopes/{id}/verify", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> verifyEnvelope(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            Optional<CertEsignRecord> record = service.getEnvelope(principal.tenantId(), id);
            if (record.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Envelope not found", false, correlationId);
            }
            boolean valid = service.verifyEnvelopeSignature(principal.tenantId(), id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", id);
            body.put("tenantId", principal.tenantId());
            body.put("signatureValid", valid);
            body.put("signatureAlgorithm", record.get().signatureAlgorithm());
            body.put("auditChecksum", record.get().auditChecksum());
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        } catch (CertEsignService.SigningUnavailableException ex) {
            return errorResponse(
                    503, "SIGNING_PROVIDER_UNAVAILABLE", ex.getMessage(), false, correlationId);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/federated-query",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> federatedQuery(
            HttpServletRequest httpRequest,
            @RequestBody(required = false) FederatedQueryRequest request) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            List<RankedEnvelopeHit> hits = service.federatedQuery(principal.tenantId(), request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("count", hits.size());
            body.put("hits", hits);
            body.put("degradedFallbackUsed", service.isTenantDegraded(principal.tenantId()));
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_INPUT", ex.getMessage(), false, correlationId);
        }
    }

    @PatchMapping(
            value = "/envelopes/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> updateState(
            HttpServletRequest httpRequest,
            @PathVariable("id") String id,
            @RequestBody(required = false) UpdateEnvelopeStateRequest request) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(httpRequest, null);
            Optional<CertEsignRecord> updated =
                    service.updateState(principal.tenantId(), id, request);
            if (updated.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Envelope not found", false, correlationId);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(envelopeResponse(updated.get(), correlationId));
        } catch (CertEsignService.SigningUnavailableException ex) {
            return errorResponse(
                    503, "SIGNING_PROVIDER_UNAVAILABLE", ex.getMessage(), false, correlationId);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (CertEsignRepository.ConflictException ex) {
            return errorResponse(409, ex.getCode(), ex.getMessage(), false, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_INPUT", ex.getMessage(), false, correlationId);
        }
    }

    @DeleteMapping(value = "/envelopes/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteEnvelope(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(httpRequest, null);
            boolean deleted = service.deleteEnvelope(principal.tenantId(), id);
            if (!deleted) {
                return errorResponse(404, "NOT_FOUND", "Envelope not found", false, correlationId);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("deleted", true);
            body.put("id", id);
            body.put("tenantId", principal.tenantId());
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getUsage(HttpServletRequest httpRequest) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            CertEsignTenantUsage usage = service.getUsage(principal.tenantId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("usage", usage);
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PostMapping(value = "/degraded-mode", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> setDegradedMode(
            HttpServletRequest httpRequest, @RequestParam("enabled") boolean enabled) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(httpRequest, null);
            service.setTenantDegradedMode(principal.tenantId(), enabled);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("degradedModeActive", enabled);
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/envelopes/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<byte[]> streamAuditEvents(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            Optional<CertEsignRecord> opt = service.getEnvelope(principal.tenantId(), id);
            if (opt.isEmpty()) {
                return ResponseEntity.status(404)
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(
                                jsonBytes(
                                        Map.of(
                                                "code",
                                                "NOT_FOUND",
                                                "message",
                                                "Envelope not found",
                                                "correlationId",
                                                correlationId)));
            }
            CertEsignRecord rec = opt.get();
            StringBuilder sse = new StringBuilder();
            rec.auditTrail()
                    .forEach(
                            t -> {
                                sse.append("id: ").append(t.id()).append("\n");
                                sse.append("event: ").append(t.eventType()).append("\n");
                                sse.append("data: ")
                                        .append(
                                                jsonString(
                                                        Map.of(
                                                                "recordId",
                                                                rec.id(),
                                                                "tenantId",
                                                                rec.tenantId(),
                                                                "seqNo",
                                                                t.seqNo(),
                                                                "state",
                                                                t.transitionState(),
                                                                "entryChecksum",
                                                                t.entryChecksum(),
                                                                "degradedFallbackUsed",
                                                                rec.degradedFallbackUsed())))
                                        .append("\n\n");
                            });
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(sse.toString().getBytes(StandardCharsets.UTF_8));
        } catch (PlatformAuthException ex) {
            return ResponseEntity.status(ex.getHttpStatus())
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(
                            jsonBytes(
                                    Map.of(
                                            "code",
                                            ex.getErrorCode(),
                                            "message",
                                            ex.getMessage(),
                                            "correlationId",
                                            correlationId)));
        }
    }

    private Map<String, Object> envelopeResponse(CertEsignRecord rec, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventType", CertEsignService.EVENT_TYPE);
        body.put("envelope", rec);
        body.put("degradedFallbackUsed", rec.degradedFallbackUsed());
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return body;
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
            int status, String code, String message, boolean retryable, String correlationId) {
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

    private String jsonString(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            return "{}";
        }
    }

    private byte[] jsonBytes(Object value) {
        return jsonString(value).getBytes(StandardCharsets.UTF_8);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
