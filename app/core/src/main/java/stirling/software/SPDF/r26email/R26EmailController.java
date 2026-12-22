package stirling.software.SPDF.r26email;

import java.util.List;
import java.util.Map;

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
import stirling.software.SPDF.r26email.R26EmailModels.CreateEmailOutcome;
import stirling.software.SPDF.r26email.R26EmailModels.CreateEmailRequest;
import stirling.software.SPDF.r26email.R26EmailModels.EmailMessageRecord;
import stirling.software.SPDF.r26email.R26EmailModels.InboundReplyWebhookRequest;
import stirling.software.SPDF.r26email.R26EmailModels.UpdateEmailStatusRequest;
import stirling.software.SPDF.r26email.R26EmailModels.UsageLedgerRecord;
import stirling.software.SPDF.r26email.R26EmailService.RateLimitExceededException;

@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r25-branded-email-edge-inbound-reply-pipe",
    "/api/v2/rj_stirling_pdf/email-edge"
})
public class R26EmailController {

    private final PlatformAuthGuard authGuard;
    private final R26EmailService service;

    public R26EmailController(PlatformAuthGuard authGuard, R26EmailService service) {
        this.authGuard = authGuard;
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<?> create(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateEmailRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateEmailOutcome outcome =
                    service.create(
                            principal.tenantId(), principal.principalId(), idempotencyKey, body);
            HttpStatus status = outcome.replay() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotent-Replay", String.valueOf(outcome.replay()))
                    .body(outcome.record());
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @GetMapping
    public ResponseEntity<?> list(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<EmailMessageRecord> items = service.list(principal.tenantId());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(items);
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> get(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            return service.get(principal.tenantId(), id)
                    .<ResponseEntity<?>>map(
                            r -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r))
                    .orElseGet(() -> error(HttpStatus.NOT_FOUND, "NOT_FOUND"));
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<?> updateStatus(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateEmailStatusRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            if (body.expectedVersion() == null) {
                return error(HttpStatus.BAD_REQUEST, "expectedVersion is required");
            }
            EmailMessageRecord updated =
                    service.updateStatus(
                            principal.tenantId(),
                            principal.principalId(),
                            id,
                            body.expectedVersion(),
                            body.status());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(updated);
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        } catch (IllegalArgumentException e) {
            HttpStatus st =
                    "NOT_FOUND".equals(e.getMessage())
                            ? HttpStatus.NOT_FOUND
                            : HttpStatus.BAD_REQUEST;
            return error(st, e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @PostMapping("/inbound")
    public ResponseEntity<?> ingestInboundReply(
            HttpServletRequest request, @RequestBody InboundReplyWebhookRequest body) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            EmailMessageRecord updated =
                    service.verifyAndIngestInboundReply(
                            principal.tenantId(), principal.principalId(), body);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(updated);
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (SecurityException e) {
            return error(HttpStatus.UNAUTHORIZED, e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        } catch (IllegalArgumentException e) {
            HttpStatus st =
                    "NOT_FOUND".equals(e.getMessage())
                            ? HttpStatus.NOT_FOUND
                            : HttpStatus.BAD_REQUEST;
            return error(st, e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            boolean deleted = service.delete(principal.tenantId(), principal.principalId(), id);
            if (!deleted) {
                return error(HttpStatus.NOT_FOUND, "NOT_FOUND");
            }
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<?> usage(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<UsageLedgerRecord> ledger = service.listUsage(principal.tenantId());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ledger);
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> stream(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal principal =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            SseEmitter emitter = service.openStream(principal.tenantId());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(emitter);
        } catch (PlatformAuthException e) {
            return error(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    private ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("error", message == null ? status.getReasonPhrase() : message));
    }

    private ResponseEntity<Map<String, String>> tooMany(String message) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .cacheControl(CacheControl.noStore())
                .header("Retry-After", "60")
                .body(Map.of("error", message));
    }
}
