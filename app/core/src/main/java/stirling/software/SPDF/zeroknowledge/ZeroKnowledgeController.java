package stirling.software.SPDF.zeroknowledge;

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

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.RamProcessRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.UpdateSessionStateRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeRecord;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeTenantUsage;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v2/rj_stirling_pdf/zero-knowledge-ram-only-processing")
public class ZeroKnowledgeController {

    private final ZeroKnowledgeService service;
    private final PlatformAuthGuard authGuard;
    private final ObjectMapper objectMapper;

    @Autowired
    public ZeroKnowledgeController(
            ZeroKnowledgeService service, PlatformAuthGuard authGuard, ObjectMapper objectMapper) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @PostMapping(
            value = "/sessions",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> processInRam(
            HttpServletRequest httpRequest,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) RamProcessRequest request) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(httpRequest, null);
            ZeroKnowledgeRecord record =
                    service.processInRam(principal.tenantId(), idempotencyKey, request);
            return ResponseEntity.status(201)
                    .cacheControl(CacheControl.noStore())
                    .body(sessionResponse(record, correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ZeroKnowledgeRepository.ConflictException ex) {
            return errorResponse(409, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_INPUT", ex.getMessage(), false, correlationId);
        }
    }

    @GetMapping(value = "/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> listSessions(HttpServletRequest httpRequest) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            List<ZeroKnowledgeRecord> sessions = service.listSessions(principal.tenantId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", principal.tenantId());
            body.put("count", sessions.size());
            body.put("sessions", sessions);
            body.put("degradedFallbackUsed", service.isTenantDegraded(principal.tenantId()));
            body.put("correlationId", correlationId);
            body.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(value = "/sessions/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> getSession(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            Optional<ZeroKnowledgeRecord> rec = service.getSession(principal.tenantId(), id);
            if (rec.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Session not found", false, correlationId);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(sessionResponse(rec.get(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/sessions/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> updateState(
            HttpServletRequest httpRequest,
            @PathVariable("id") String id,
            @RequestBody(required = false) UpdateSessionStateRequest request) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(httpRequest, null);
            Optional<ZeroKnowledgeRecord> updated =
                    service.updateState(principal.tenantId(), id, request);
            if (updated.isEmpty()) {
                return errorResponse(404, "NOT_FOUND", "Session not found", false, correlationId);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(sessionResponse(updated.get(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (ZeroKnowledgeRepository.ConflictException ex) {
            return errorResponse(409, ex.getErrorCode(), ex.getMessage(), false, correlationId);
        } catch (IllegalArgumentException ex) {
            return errorResponse(400, "INVALID_INPUT", ex.getMessage(), false, correlationId);
        }
    }

    @DeleteMapping(value = "/sessions/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> deleteSession(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireAdmin(httpRequest, null);
            boolean deleted = service.deleteSession(principal.tenantId(), id);
            if (!deleted) {
                return errorResponse(404, "NOT_FOUND", "Session not found", false, correlationId);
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
            ZeroKnowledgeTenantUsage usage = service.getUsage(principal.tenantId());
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

    @GetMapping(value = "/sessions/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<byte[]> streamEvents(
            HttpServletRequest httpRequest, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(httpRequest);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(httpRequest, null);
            Optional<ZeroKnowledgeRecord> opt = service.getSession(principal.tenantId(), id);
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
                                                "Session not found",
                                                "correlationId",
                                                correlationId)));
            }
            ZeroKnowledgeRecord rec = opt.get();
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
                                                                "circuitState",
                                                                rec.circuitState())))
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

    private Map<String, Object> sessionResponse(ZeroKnowledgeRecord rec, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventType", ZeroKnowledgeService.EVENT_TYPE);
        body.put("session", rec);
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
