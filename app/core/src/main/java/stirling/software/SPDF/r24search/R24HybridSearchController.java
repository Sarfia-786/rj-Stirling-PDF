package stirling.software.SPDF.r24search;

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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r24search.R24HybridSearchModels.HybridQueryRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.HybridSearchResponse;
import stirling.software.SPDF.r24search.R24HybridSearchModels.IndexDocumentOutcome;
import stirling.software.SPDF.r24search.R24HybridSearchModels.IndexDocumentRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchConflictException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchDocumentRecord;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchNotFoundException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchRateLimitException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchValidationException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UpdateDocumentRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UsageLedgerRecord;

/**
 * REST and SSE controller for R43-F14 (R24 Hybrid Lexical-Vector Search Adapter).
 *
 * <p>Enforces fail-closed {@link PlatformAuthGuard} checks, strict tenant isolation, idempotent
 * writes, optimistic locking, rate limiting, and {@code Cache-Control: no-store} on every endpoint.
 */
@RestController
@RequestMapping({
    "/api/v2/rj_stirling_pdf/r24-hybrid-lexical-vector-search-adapter",
    "/api/v2/rj_stirling_pdf/hybrid-search"
})
public class R24HybridSearchController {

    private final PlatformAuthGuard authGuard;
    private final R24HybridSearchService searchService;

    @Autowired
    public R24HybridSearchController(
            PlatformAuthGuard authGuard, R24HybridSearchService searchService) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.searchService =
                Objects.requireNonNull(searchService, "searchService must not be null");
    }

    @PostMapping(
            value = "/documents",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> indexDocument(
            HttpServletRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) IndexDocumentRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            String expectedTenantId = body == null ? null : body.tenantId();
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, expectedTenantId);
            String resolvedIdempotencyKey =
                    (idempotencyKey == null || idempotencyKey.isBlank())
                            ? request.getHeader("Idempotency-Key")
                            : idempotencyKey;
            IndexDocumentOutcome outcome =
                    searchService.indexDocument(principal, resolvedIdempotencyKey, body);
            HttpStatus status = outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .cacheControl(CacheControl.noStore())
                    .header("X-Idempotency-Replay", String.valueOf(outcome.replayed()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(outcome.document());
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @GetMapping(value = "/documents", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listDocuments(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantId);
            List<SearchDocumentRecord> documents = searchService.listDocuments(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", documents.size());
            payload.put("documents", documents);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @GetMapping(value = "/documents/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getDocument(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantId);
            SearchDocumentRecord doc = searchService.getDocument(principal, id);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(doc);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @PatchMapping(
            value = "/documents/{id}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateDocument(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestBody(required = false) UpdateDocumentRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            String expectedTenantId = body == null ? null : body.tenantId();
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, expectedTenantId);
            SearchDocumentRecord updated = searchService.updateDocument(principal, id, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(updated);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @DeleteMapping(value = "/documents/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteDocument(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireWrite(request, tenantId);
            SearchDocumentRecord deleted = searchService.deleteDocument(principal, id);
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("deleted", true);
            receipt.put("id", deleted.id());
            receipt.put("documentId", deleted.documentId());
            receipt.put("tenantId", deleted.tenantId());
            receipt.put("correlationId", principal.correlationId());
            receipt.put("timestamp", Instant.now().toString());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(receipt);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @PostMapping(
            value = "/query",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> hybridQuery(
            HttpServletRequest request, @RequestBody(required = false) HybridQueryRequest body) {
        String correlationId = resolveCorrelationId(request);
        try {
            String expectedTenantId = body == null ? null : body.tenantId();
            PlatformAuthPrincipal principal = authGuard.requireRead(request, expectedTenantId);
            HybridSearchResponse response = searchService.hybridSearch(principal, body);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listUsage(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantId);
            List<UsageLedgerRecord> ledger = searchService.listUsage(principal);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tenantId", principal.tenantId());
            payload.put("count", ledger.size());
            payload.put("entries", ledger);
            payload.put("correlationId", principal.correlationId());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> streamCheckpoints(
            HttpServletRequest request,
            @RequestParam(value = "tenantId", required = false) String tenantId) {
        String correlationId = resolveCorrelationId(request);
        try {
            PlatformAuthPrincipal principal = authGuard.requireRead(request, tenantId);
            SseEmitter emitter = searchService.openCheckpointStream(principal);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(emitter);
        } catch (RuntimeException ex) {
            return mapException(ex, correlationId);
        }
    }

    private ResponseEntity<Map<String, Object>> mapException(
            RuntimeException ex, String correlationId) {
        if (ex instanceof PlatformAuthException authEx) {
            return authGuard.toErrorResponse(authEx, correlationId);
        }
        if (ex instanceof SearchValidationException valEx) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    valEx.getErrorCode(),
                    valEx.getMessage(),
                    false,
                    correlationId);
        }
        if (ex instanceof SearchNotFoundException notFoundEx) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    notFoundEx.getErrorCode(),
                    notFoundEx.getMessage(),
                    false,
                    correlationId);
        }
        if (ex instanceof SearchConflictException conflictEx) {
            return errorResponse(
                    HttpStatus.CONFLICT,
                    conflictEx.getErrorCode(),
                    conflictEx.getMessage(),
                    false,
                    correlationId);
        }
        if (ex instanceof SearchRateLimitException rateEx) {
            Map<String, Object> body =
                    errorBody(rateEx.getErrorCode(), rateEx.getMessage(), true, correlationId);
            body.put("retryAfterSeconds", rateEx.getRetryAfterSeconds());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .cacheControl(CacheControl.noStore())
                    .header("Retry-After", String.valueOf(rateEx.getRetryAfterSeconds()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        }
        return errorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Unexpected error processing hybrid search request",
                true,
                correlationId);
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status,
            String code,
            String message,
            boolean retryable,
            String correlationId) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(errorBody(code, message, retryable, correlationId));
    }

    private static Map<String, Object> errorBody(
            String code, String message, boolean retryable, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("retryable", retryable);
        body.put("degradedFallbackUsed", false);
        body.put("correlationId", correlationId);
        body.put("timestamp", Instant.now().toString());
        return body;
    }

    private static String resolveCorrelationId(HttpServletRequest request) {
        String hdr = request == null ? null : request.getHeader("X-Correlation-Id");
        return (hdr == null || hdr.isBlank()) ? UUID.randomUUID().toString() : hdr.trim();
    }
}
