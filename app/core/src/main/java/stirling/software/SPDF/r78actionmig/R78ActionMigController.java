package stirling.software.SPDF.r78actionmig;

import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationResponse;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationUsageRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.CreateActionMigrationRequest;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ErrorResponse;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.MigrationStatus;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.UpdateActionMigrationStatusRequest;
import stirling.software.SPDF.r78actionmig.R78ActionMigService.ConflictException;
import stirling.software.SPDF.r78actionmig.R78ActionMigService.NotFoundException;
import stirling.software.SPDF.r78actionmig.R78ActionMigService.ValidationException;

/** REST controller for R43-F78 (One-Click Adobe/Foxit Action Migrator). */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/one-click-adobe-foxit-action-migrator",
    "/api/v2/rj_stirling_pdf/action-migrator"
})
public class R78ActionMigController {

    private final R78ActionMigService service;
    private final PlatformAuthGuard authGuard;

    @Autowired
    public R78ActionMigController(R78ActionMigService service, PlatformAuthGuard authGuard) {
        this.service = service;
        this.authGuard = authGuard;
    }

    @PostMapping
    public ResponseEntity<?> createMigration(
            HttpServletRequest request, @RequestBody CreateActionMigrationRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String tenantId = request.getHeader("X-Tenant-Id");
            String actorId = resolveActorId(request);
            ActionMigrationResponse response =
                    service.createMigration(tenantId, actorId, correlationId, body);
            HttpStatus status = response.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .header("X-Correlation-Id", correlationId)
                    .body(response);
        } catch (ValidationException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("VALIDATION_ERROR", ex.getMessage(), correlationId));
        } catch (ConflictException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("CONFLICT", ex.getMessage(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getMigration(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            String tenantId = request.getHeader("X-Tenant-Id");
            String actorId = resolveActorId(request);
            ActionMigrationResponse response =
                    service.getMigration(tenantId, id, actorId, correlationId);
            return ResponseEntity.ok().header("X-Correlation-Id", correlationId).body(response);
        } catch (NotFoundException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("NOT_FOUND", ex.getMessage(), correlationId));
        } catch (ValidationException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("VALIDATION_ERROR", ex.getMessage(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping
    public ResponseEntity<?> listMigrations(
            HttpServletRequest request,
            @RequestParam(name = "status", required = false) MigrationStatus status,
            @RequestParam(name = "limit", required = false) Integer limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            String tenantId = request.getHeader("X-Tenant-Id");
            List<ActionMigrationResponse> responses =
                    service.listMigrations(tenantId, status, limit, correlationId);
            return ResponseEntity.ok().header("X-Correlation-Id", correlationId).body(responses);
        } catch (ValidationException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("VALIDATION_ERROR", ex.getMessage(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @PatchMapping("/{id}/status")
    public ResponseEntity<?> transitionStatus(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody UpdateActionMigrationStatusRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String tenantId = request.getHeader("X-Tenant-Id");
            String actorId = resolveActorId(request);
            ActionMigrationResponse response =
                    service.transitionStatus(tenantId, id, actorId, correlationId, body);
            return ResponseEntity.ok().header("X-Correlation-Id", correlationId).body(response);
        } catch (NotFoundException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("NOT_FOUND", ex.getMessage(), correlationId));
        } catch (ConflictException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("CONFLICT", ex.getMessage(), correlationId));
        } catch (ValidationException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("VALIDATION_ERROR", ex.getMessage(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteMigration(
            HttpServletRequest request, @PathVariable("id") String id) {
        String correlationId = resolveCorrelationId(request);
        try {
            authGuard.requireWrite(request, request.getHeader("X-Tenant-Id"));
            String tenantId = request.getHeader("X-Tenant-Id");
            service.deleteMigration(tenantId, id);
            return ResponseEntity.noContent().header("X-Correlation-Id", correlationId).build();
        } catch (NotFoundException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("NOT_FOUND", ex.getMessage(), correlationId));
        } catch (ValidationException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("VALIDATION_ERROR", ex.getMessage(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    @GetMapping("/{id}/usage")
    public ResponseEntity<?> listUsage(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(name = "limit", required = false) Integer limit) {
        String correlationId = resolveCorrelationId(request);
        try {
            authGuard.requireRead(request, request.getHeader("X-Tenant-Id"));
            String tenantId = request.getHeader("X-Tenant-Id");
            List<ActionMigrationUsageRecord> usage = service.listUsage(tenantId, id, limit);
            return ResponseEntity.ok().header("X-Correlation-Id", correlationId).body(usage);
        } catch (NotFoundException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("NOT_FOUND", ex.getMessage(), correlationId));
        } catch (ValidationException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header("X-Correlation-Id", correlationId)
                    .body(new ErrorResponse("VALIDATION_ERROR", ex.getMessage(), correlationId));
        } catch (PlatformAuthException ex) {
            return authGuard.toErrorResponse(ex, correlationId);
        }
    }

    private String resolveCorrelationId(HttpServletRequest request) {
        String header = request.getHeader("X-Correlation-Id");
        return (header == null || header.isBlank()) ? UUID.randomUUID().toString() : header.trim();
    }

    private String resolveActorId(HttpServletRequest request) {
        return request.getRemoteUser() != null
                ? request.getRemoteUser()
                : "authenticated-principal";
    }
}
