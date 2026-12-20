package stirling.software.SPDF.r22crdt;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
import stirling.software.SPDF.r22crdt.R22CrdtModels.ApplyDeltaOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.ApplyDeltaRequest;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CrdtSnapshotRecord;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CreateSnapshotOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CreateSnapshotRequest;
import stirling.software.SPDF.r22crdt.R22CrdtModels.DeleteSnapshotOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.UsageLedgerRecord;
import stirling.software.SPDF.r22crdt.R22CrdtRepository.IdempotencyConflictException;
import stirling.software.SPDF.r22crdt.R22CrdtRepository.SnapshotNotFoundException;
import stirling.software.SPDF.r22crdt.R22CrdtRepository.VersionConflictException;
import stirling.software.SPDF.r22crdt.R22CrdtService.RateLimitExceededException;

/**
 * REST controller for R43-F22 CRDT Multiplayer Co-Editing & Presence.
 *
 * <p>Exposed at both canonical route aliases with strict fail-closed {@link PlatformAuthGuard}
 * enforcement, deterministic CRDT delta merging, optimistic locking, idempotency, rate limiting,
 * and CloudEvents 1.0 SSE streaming.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r11-crdt-multiplayer-co-editing-presence",
    "/api/v2/rj_stirling_pdf/collab-crdt"
})
public class R22CrdtController {

    private final R22CrdtService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R22CrdtController(R22CrdtService service, PlatformAuthGuard authGuard) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
    }

    @PostMapping(
            value = "",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createSnapshot(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateSnapshotRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            String effectiveIdemKey =
                    (idempotencyKey != null && !idempotencyKey.isBlank())
                            ? idempotencyKey
                            : request.getHeader("Idempotency-Key");
            CreateSnapshotOutcome outcome =
                    service.createSnapshot(
                            principal.tenantId(), principal.principalId(), body, effectiveIdemKey);
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(outcome);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null);
        } catch (IdempotencyConflictException ex) {
            return errorResponse(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", ex.getMessage(), null);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    @GetMapping(value = "", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listSnapshots(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<CrdtSnapshotRecord> items = service.listSnapshots(principal.tenantId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("items", items);
            body.put("count", items.size());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getSnapshot(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            CrdtSnapshotRecord snapshot = service.getSnapshot(principal.tenantId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(snapshot);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null);
        } catch (SnapshotNotFoundException ex) {
            return errorResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), null);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    @PatchMapping(
            value = "/{id}/delta",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> applyDelta(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody ApplyDeltaRequest body) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            ApplyDeltaOutcome outcome =
                    service.applyDelta(principal.tenantId(), principal.principalId(), id, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(outcome);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null);
        } catch (SnapshotNotFoundException ex) {
            return errorResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), null);
        } catch (VersionConflictException ex) {
            return errorResponse(HttpStatus.CONFLICT, "VERSION_CONFLICT", ex.getMessage(), null);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteSnapshot(
            HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            DeleteSnapshotOutcome outcome =
                    service.deleteSnapshot(principal.tenantId(), principal.principalId(), id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(outcome);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", ex.getMessage(), null);
        } catch (SnapshotNotFoundException ex) {
            return errorResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), null);
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> items = service.listUsage(principal.tenantId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("items", items);
            body.put("count", items.size());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = service.subscribe(principal.tenantId(), principal.principalId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, request.getHeader("X-Correlation-Id"));
        } catch (RateLimitExceededException ex) {
            return errorResponse(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    ex.getMessage(),
                    ex.getRetryAfterSeconds());
        }
    }

    private ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String code, String message, Long retryAfterSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("code", code);
        body.put("message", message);
        body.put("status", status.value());
        body.put("timestamp", Instant.now().toString());
        ResponseEntity.BodyBuilder builder =
                ResponseEntity.status(status)
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON);
        if (retryAfterSeconds != null) {
            builder.header("Retry-After", String.valueOf(retryAfterSeconds));
        }
        return builder.body(body);
    }
}
