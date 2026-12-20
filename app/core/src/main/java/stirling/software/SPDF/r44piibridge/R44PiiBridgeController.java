package stirling.software.SPDF.r44piibridge;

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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeException;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeRecord;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CreateBridgeRequest;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CreateBridgeResult;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UpdateBridgeRequest;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UsageLedgerEntry;

/** REST controller for R43-F44 (R34 Neural PII-to-Redaction Bridge). */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r34-neural-pii-to-redaction-bridge",
    "/api/v2/rj_stirling_pdf/pii-redaction-bridge"
})
public class R44PiiBridgeController {

    private final R44PiiBridgeService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R44PiiBridgeController(R44PiiBridgeService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> create(
            HttpServletRequest request, @RequestBody CreateBridgeRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String idempotencyKey = request.getHeader("Idempotency-Key");
            CreateBridgeResult result =
                    service.createBridge(
                            principal.tenantId(),
                            principal.principalId(),
                            idempotencyKey,
                            correlationId,
                            body);
            return ResponseEntity.status(result.httpStatus())
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .header("X-Idempotency-Replayed", String.valueOf(result.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.bridge());
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> list(
            HttpServletRequest request,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<BridgeRecord> items = service.listBridges(principal.tenantId(), limit);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("items", items);
            payload.put("count", items.size());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getById(HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            BridgeRecord record = service.getBridge(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .eTag("\"" + record.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    @PutMapping(
            path = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updatePut(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateBridgeRequest body) {
        return handleUpdate(request, id, body);
    }

    @PatchMapping(
            path = "/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updatePatch(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateBridgeRequest body) {
        return handleUpdate(request, id, body);
    }

    @DeleteMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> delete(HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            service.deleteBridge(principal.tenantId(), principal.principalId(), id, correlationId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("deleted", true);
            body.put("id", id);
            body.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(path = "/{id}/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<UsageLedgerEntry> entries = service.listUsage(principal.tenantId(), id, limit);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("bridgeId", id);
            payload.put("entries", entries);
            payload.put("count", entries.size());
            payload.put("correlationId", correlationId);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    @GetMapping(path = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> events(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            SseEmitter emitter = service.subscribeEvents(principal.tenantId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .header("X-Accel-Buffering", "no")
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    private ResponseEntity<?> handleUpdate(
            HttpServletRequest request, String id, UpdateBridgeRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            BridgeRecord updated =
                    service.updateBridge(
                            principal.tenantId(), principal.principalId(), id, correlationId, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlationId)
                    .eTag("\"" + updated.version() + "\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        } catch (BridgeException ex) {
            return toBridgeErrorResponse(ex, correlationId);
        }
    }

    private static ResponseEntity<Map<String, Object>> toBridgeErrorResponse(
            BridgeException ex, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getErrorCode());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        body.put("degradedFallbackUsed", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus())
                .cacheControl(CacheControl.noStore())
                .header("X-Correlation-Id", correlationId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
