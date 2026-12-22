package stirling.software.SPDF.r17storage;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
import stirling.software.SPDF.r17storage.R17StorageModels.CreatePartitionOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.CreatePartitionRequest;
import stirling.software.SPDF.r17storage.R17StorageModels.DeletePartitionOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.PartitionDetailOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.StoragePartitionRecord;
import stirling.software.SPDF.r17storage.R17StorageModels.UpdateBackupOutcome;
import stirling.software.SPDF.r17storage.R17StorageModels.UpdateBackupRequest;
import stirling.software.SPDF.r17storage.R17StorageModels.UsageLedgerRecord;
import stirling.software.SPDF.r17storage.R17StorageRepository.IdempotencyConflictException;
import stirling.software.SPDF.r17storage.R17StorageRepository.ResourceNotFoundException;
import stirling.software.SPDF.r17storage.R17StorageRepository.VersionConflictException;
import stirling.software.SPDF.r17storage.R17StorageService.RateLimitExceededException;
import stirling.software.SPDF.r17storage.R17StorageService.ValidationException;

/** REST controller for R43-F17 Postgres/Object-Store Partitioning & Backup. */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/postgres-object-store-partitioning-backup",
    "/api/v2/rj_stirling_pdf/storage-partitions"
})
public class R17StorageController {

    private final PlatformAuthGuard authGuard;
    private final R17StorageService storageService;

    @Autowired
    public R17StorageController(PlatformAuthGuard authGuard, R17StorageService storageService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.storageService =
                Objects.requireNonNull(storageService, "storageService must not be null");
    }

    @PostMapping("")
    public ResponseEntity<Map<String, Object>> createPartition(
            @RequestBody(required = false) CreatePartitionRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            CreatePartitionOutcome outcome =
                    storageService.createPartition(principal, body, idempotencyKey);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("partition", outcome.partition());
            payload.put("initialBackup", outcome.initialBackup());
            payload.put("route", outcome.route());
            payload.put("event", outcome.event());
            payload.put("replayed", outcome.replayed());
            payload.put("latencyMs", outcome.latencyMs());
            payload.put("correlationId", principal.correlationId());
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping("")
    public ResponseEntity<Map<String, Object>> listPartitions(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<StoragePartitionRecord> partitions = storageService.listPartitions(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", partitions.size());
            payload.put("degradedMode", storageService.isTenantDegraded(principal.tenantId()));
            payload.put("partitions", partitions);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getPartition(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            PartitionDetailOutcome outcome = storageService.getPartition(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("partition", outcome.partition());
            payload.put("backups", outcome.backups());
            payload.put("route", outcome.route());
            payload.put("latencyMs", outcome.latencyMs());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Map<String, Object>> recordBackupOutcome(
            @PathVariable("id") String id,
            @RequestBody(required = false) UpdateBackupRequest body,
            HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            UpdateBackupOutcome outcome = storageService.recordBackupOutcome(principal, id, body);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("partition", outcome.partition());
            payload.put("backupSnapshot", outcome.backupSnapshot());
            payload.put("event", outcome.event());
            payload.put("latencyMs", outcome.latencyMs());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deletePartition(
            @PathVariable("id") String id, HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, null);
            DeletePartitionOutcome outcome = storageService.deletePartition(principal, id);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("deletedPartitionId", outcome.deletedPartitionId());
            payload.put("deletedBackupCount", outcome.deletedBackupCount());
            payload.put("event", outcome.event());
            payload.put("latencyMs", outcome.latencyMs());
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> listUsage(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            List<UsageLedgerRecord> entries = storageService.listUsageLedger(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", entries.size());
            payload.put("entries", entries);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamEvents(HttpServletRequest request) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, null);
            SseEmitter emitter = storageService.subscribeStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (RuntimeException ex) {
            return handleException(ex, correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> handleException(
            RuntimeException ex, String correlationId) {
        if (ex instanceof PlatformAuthException authEx) {
            return authGuard.toErrorResponse(authEx, correlationId);
        }
        if (ex instanceof ValidationException) {
            return buildError(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_ERROR",
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof IdempotencyConflictException) {
            return buildError(
                    HttpStatus.CONFLICT,
                    R17StorageRepository.CODE_IDEMPOTENCY_CONFLICT,
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof VersionConflictException) {
            return buildError(
                    HttpStatus.CONFLICT,
                    R17StorageRepository.CODE_VERSION_CONFLICT,
                    ex.getMessage(),
                    true,
                    correlationId,
                    null);
        }
        if (ex instanceof ResourceNotFoundException) {
            return buildError(
                    HttpStatus.NOT_FOUND,
                    R17StorageRepository.CODE_NOT_FOUND,
                    ex.getMessage(),
                    false,
                    correlationId,
                    null);
        }
        if (ex instanceof RateLimitExceededException rateEx) {
            return buildError(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    rateEx.getMessage(),
                    true,
                    correlationId,
                    rateEx.getRetryAfterSeconds());
        }
        return buildError(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Unexpected storage partitioning error",
                false,
                correlationId,
                null);
    }

    private ResponseEntity<Map<String, Object>> buildError(
            HttpStatus status,
            String code,
            String message,
            boolean retryable,
            String correlationId,
            Long retryAfterSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        ResponseEntity.BodyBuilder builder =
                ResponseEntity.status(status)
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON);
        if (retryAfterSeconds != null) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        }
        return builder.body(body);
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
