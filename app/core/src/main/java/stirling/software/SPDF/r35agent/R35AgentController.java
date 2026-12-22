package stirling.software.SPDF.r35agent;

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
import stirling.software.SPDF.r35agent.R35AgentModels.CreateAgentOutcome;
import stirling.software.SPDF.r35agent.R35AgentModels.CreateAgentRequest;
import stirling.software.SPDF.r35agent.R35AgentModels.DomainAgentRecord;
import stirling.software.SPDF.r35agent.R35AgentModels.UpdateAgentRequest;
import stirling.software.SPDF.r35agent.R35AgentModels.UsageLedgerRecord;
import stirling.software.SPDF.r35agent.R35AgentService.RateLimitExceededException;

@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/self-optimizing-autonomous-domain-agent-v2",
    "/api/v2/rj_stirling_pdf/domain-agent-v2"
})
public class R35AgentController {

    private final PlatformAuthGuard authGuard;
    private final R35AgentService service;

    public R35AgentController(PlatformAuthGuard authGuard, R35AgentService service) {
        this.authGuard = authGuard;
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<?> create(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateAgentRequest body) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            CreateAgentOutcome outcome =
                    service.create(p.tenantId(), p.principalId(), idempotencyKey, body);
            return ResponseEntity.status(outcome.replay() ? HttpStatus.OK : HttpStatus.CREATED)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotent-Replay", String.valueOf(outcome.replay()))
                    .body(outcome.record());
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        } catch (IllegalArgumentException e) {
            return err(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            return err(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @GetMapping
    public ResponseEntity<?> list(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<DomainAgentRecord> items = service.list(p.tenantId());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(items);
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> get(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            return service.get(p.tenantId(), id)
                    .<ResponseEntity<?>>map(
                            r -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r))
                    .orElseGet(() -> err(HttpStatus.NOT_FOUND, "NOT_FOUND"));
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<?> update(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateAgentRequest body) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            if (body.expectedVersion() == null) {
                return err(HttpStatus.BAD_REQUEST, "expectedVersion is required");
            }
            DomainAgentRecord updated =
                    service.update(
                            p.tenantId(),
                            p.principalId(),
                            id,
                            body.expectedVersion(),
                            body.status(),
                            body.observedLatencyMs());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(updated);
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        } catch (IllegalArgumentException e) {
            return err(
                    "NOT_FOUND".equals(e.getMessage())
                            ? HttpStatus.NOT_FOUND
                            : HttpStatus.BAD_REQUEST,
                    e.getMessage());
        } catch (IllegalStateException e) {
            return err(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(HttpServletRequest request, @PathVariable("id") String id) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            if (!service.delete(p.tenantId(), p.principalId(), id)) {
                return err(HttpStatus.NOT_FOUND, "NOT_FOUND");
            }
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<?> usage(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            List<UsageLedgerRecord> ledger = service.listUsage(p.tenantId());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ledger);
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> stream(HttpServletRequest request) {
        try {
            PlatformAuthPrincipal p =
                    authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            SseEmitter emitter = service.openStream(p.tenantId());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(emitter);
        } catch (PlatformAuthException e) {
            return err(HttpStatus.valueOf(e.getHttpStatus()), e.getMessage());
        } catch (RateLimitExceededException e) {
            return tooMany(e.getMessage());
        }
    }

    private ResponseEntity<Map<String, String>> err(HttpStatus status, String msg) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("error", msg == null ? status.getReasonPhrase() : msg));
    }

    private ResponseEntity<Map<String, String>> tooMany(String msg) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .cacheControl(CacheControl.noStore())
                .header("Retry-After", "60")
                .body(Map.of("error", msg));
    }
}
