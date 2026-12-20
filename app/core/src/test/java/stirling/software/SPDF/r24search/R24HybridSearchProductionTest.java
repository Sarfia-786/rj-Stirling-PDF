package stirling.software.SPDF.r24search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r24search.R24HybridSearchModels.HybridQueryRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.HybridSearchResponse;
import stirling.software.SPDF.r24search.R24HybridSearchModels.IndexDocumentRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchDocumentRecord;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchHit;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UpdateDocumentRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R24HybridSearchProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R24HybridSearchRepository repository;
    private R24HybridSearchService service;
    private R24HybridSearchController controller;

    private String tenantAEditorToken;
    private String tenantAViewerToken;
    private String tenantBEditorToken;

    @BeforeEach
    void setUp() {
        byte[] ephemeralKey = new byte[32];
        new SecureRandom().nextBytes(ephemeralKey);
        ObjectMapper objectMapper = new ObjectMapper();
        this.tokenCodec = new PlatformTokenCodec(ephemeralKey, objectMapper, Clock.systemUTC());
        this.authGuard = new PlatformAuthGuard(tokenCodec);
        this.repository = new R24HybridSearchRepository(null, objectMapper);
        this.service = new R24HybridSearchService(repository, Clock.systemUTC(), 100, 1.0);
        this.controller = new R24HybridSearchController(authGuard, service);

        this.tenantAEditorToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-a-editor", Set.of("EDITOR"), Duration.ofHours(1));
        this.tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-a-viewer", Set.of("VIEWER"), Duration.ofHours(1));
        this.tenantBEditorToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user-b-editor", Set.of("EDITOR"), Duration.ofHours(1));
    }

    @Test
    void rejectsMissingAuthAndSpoofedHeadersWith401() {
        MockHttpServletRequest missingAuthReq = new MockHttpServletRequest("GET", "/documents");
        ResponseEntity<?> missingResp = controller.listDocuments(missingAuthReq, null);
        assertEquals(401, missingResp.getStatusCode().value());
        assertEquals("no-store", missingResp.getHeaders().getCacheControl());

        MockHttpServletRequest spoofedReq = new MockHttpServletRequest("POST", "/documents");
        spoofedReq.addHeader("X-Tenant-Id", "tenant-a");
        spoofedReq.addHeader("X-User-Id", "admin");
        spoofedReq.addHeader("X-Roles", "ADMIN");
        spoofedReq.addHeader("Authorization", "Bearer stirling_v2.forged.signature");
        IndexDocumentRequest body =
                new IndexDocumentRequest(
                        "tenant-a",
                        "doc-1",
                        "Title",
                        "Content",
                        List.of(1.0, 0.0, 0.0, 0.0),
                        List.of("pdf"));
        ResponseEntity<?> spoofedResp = controller.indexDocument(spoofedReq, "idem-spoof", body);
        assertEquals(401, spoofedResp.getStatusCode().value());
        assertEquals("no-store", spoofedResp.getHeaders().getCacheControl());
    }

    @Test
    void rejectsCrossTenantMismatchAndViewerWriteWith403() {
        // X-Tenant-Id header contradicts authenticated token tenant -> 403
        MockHttpServletRequest headerMismatchReq =
                authedRequest("GET", "/documents", tenantAEditorToken);
        headerMismatchReq.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<?> mismatchResp = controller.listDocuments(headerMismatchReq, null);
        assertEquals(403, mismatchResp.getStatusCode().value());

        // Query param / body tenant contradicts authenticated token tenant -> 403
        MockHttpServletRequest crossTenantQueryReq =
                authedRequest("POST", "/query", tenantAEditorToken);
        HybridQueryRequest crossTenantQuery =
                new HybridQueryRequest(
                        "tenant-b", "invoice", List.of(1.0, 0.0, 0.0, 0.0), 5, 60, 1.0, 1.0, null);
        ResponseEntity<?> crossTenantResp =
                controller.hybridQuery(crossTenantQueryReq, crossTenantQuery);
        assertEquals(403, crossTenantResp.getStatusCode().value());

        // VIEWER role attempting write -> 403
        MockHttpServletRequest viewerWriteReq =
                authedRequest("POST", "/documents", tenantAViewerToken);
        IndexDocumentRequest writeBody =
                new IndexDocumentRequest(
                        "tenant-a",
                        "doc-viewer",
                        "Unauthorized Write",
                        "Should be rejected",
                        List.of(0.5, 0.5, 0.0, 0.0),
                        List.of("draft"));
        ResponseEntity<?> viewerResp =
                controller.indexDocument(viewerWriteReq, "idem-viewer-write", writeBody);
        assertEquals(403, viewerResp.getStatusCode().value());
    }

    @Test
    void hybridBm25QuantizedCosineRrfRanksFusedHitHighest() {
        // Doc 1: strong lexical match only, anti-aligned vector
        indexDoc(
                tenantAEditorToken,
                "idem-lex",
                "doc-lexical-only",
                "Quarterly Invoice Audit",
                "quarterly invoice audit quarterly invoice audit ledger reconciliation",
                List.of(-1.0, 0.0, 0.0, 0.0),
                List.of("finance"));

        // Doc 2: strong vector match only, unrelated lexical text
        indexDoc(
                tenantAEditorToken,
                "idem-vec",
                "doc-vector-only",
                "Oceanography Notes",
                "marine biology coral reefs salinity temperature gradient",
                List.of(0.95, 0.05, 0.0, 0.0),
                List.of("science"));

        // Doc 3: hybrid match (matches both BM25 lexical and quantized cosine vector)
        indexDoc(
                tenantAEditorToken,
                "idem-hyb",
                "doc-hybrid-match",
                "Quarterly Invoice Audit Summary",
                "quarterly invoice audit compliance review summary",
                List.of(0.88, 0.12, 0.0, 0.0),
                List.of("finance"));

        // Doc 4: distractor with orthogonal vector and unrelated text
        indexDoc(
                tenantAEditorToken,
                "idem-dist",
                "doc-distractor",
                "Weather Almanac",
                "monsoon rainfall barometric pressure forecast",
                List.of(0.0, 0.0, 1.0, 0.0),
                List.of("weather"));

        MockHttpServletRequest queryReq = authedRequest("POST", "/query", tenantAEditorToken);
        HybridQueryRequest query =
                new HybridQueryRequest(
                        "tenant-a",
                        "quarterly invoice audit",
                        List.of(0.9, 0.1, 0.0, 0.0),
                        5,
                        60,
                        1.0,
                        1.0,
                        null);
        ResponseEntity<?> resp = controller.hybridQuery(queryReq, query);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("no-store", resp.getHeaders().getCacheControl());

        HybridSearchResponse body = assertInstanceOf(HybridSearchResponse.class, resp.getBody());
        assertEquals(60, body.rrfK());
        assertFalse(body.degradedFallbackUsed());
        assertEquals("HYBRID_RRF", body.searchMode());
        assertTrue(body.hits().size() >= 3);

        SearchHit topHit = body.hits().get(0);
        assertEquals("doc-hybrid-match", topHit.documentId());
        assertNotNull(topHit.bm25Rank());
        assertNotNull(topHit.vectorRank());
        assertTrue(topHit.bm25Score() > 0.0);
        assertTrue(topHit.vectorScore() > 0.95);
        assertTrue(topHit.rrfScore() > body.hits().get(1).rrfScore());
    }

    @Test
    void enforcesStrictTenantPredicatePushdownOnSearchAndReads() {
        SearchDocumentRecord tenantBDoc =
                indexDoc(
                        tenantBEditorToken,
                        "idem-b-1",
                        "doc-secret-b",
                        "Confidential Merger Term Sheet",
                        "confidential merger term sheet acquisition valuation",
                        List.of(1.0, 0.0, 0.0, 0.0),
                        List.of("secret"));

        indexDoc(
                tenantAEditorToken,
                "idem-a-1",
                "doc-public-a",
                "Employee Handbook",
                "standard onboarding policy and office hours",
                List.of(0.0, 1.0, 0.0, 0.0),
                List.of("hr"));

        // Tenant A searches for Tenant B's exact keywords + exact vector -> must NOT leak Tenant B
        MockHttpServletRequest queryReq = authedRequest("POST", "/query", tenantAEditorToken);
        HybridQueryRequest query =
                new HybridQueryRequest(
                        "tenant-a",
                        "confidential merger term sheet",
                        List.of(1.0, 0.0, 0.0, 0.0),
                        10,
                        60,
                        1.0,
                        1.0,
                        null);
        ResponseEntity<?> queryResp = controller.hybridQuery(queryReq, query);
        assertEquals(200, queryResp.getStatusCode().value());
        HybridSearchResponse searchBody =
                assertInstanceOf(HybridSearchResponse.class, queryResp.getBody());
        assertEquals(1, searchBody.totalCandidatesEvaluated());
        assertTrue(
                searchBody.hits().stream().noneMatch(h -> h.documentId().equals("doc-secret-b")));

        // Direct GET by Tenant B's checkpoint ID using Tenant A credentials -> 404
        MockHttpServletRequest getReq =
                authedRequest("GET", "/documents/" + tenantBDoc.id(), tenantAEditorToken);
        ResponseEntity<?> getResp = controller.getDocument(getReq, tenantBDoc.id(), null);
        assertEquals(404, getResp.getStatusCode().value());
    }

    @Test
    void enforcesIdempotencyReplay200AndDivergentPayload409() {
        IndexDocumentRequest payload =
                new IndexDocumentRequest(
                        "tenant-a",
                        "doc-idem-1",
                        "Tax Return 2026",
                        "Annual federal tax filing summary",
                        List.of(0.2, 0.8, 0.1, -0.3),
                        List.of("tax", "2026"));

        MockHttpServletRequest firstReq = authedRequest("POST", "/documents", tenantAEditorToken);
        ResponseEntity<?> firstResp = controller.indexDocument(firstReq, "idem-key-100", payload);
        assertEquals(201, firstResp.getStatusCode().value());
        assertEquals("false", firstResp.getHeaders().getFirst("X-Idempotency-Replay"));
        SearchDocumentRecord firstDoc =
                assertInstanceOf(SearchDocumentRecord.class, firstResp.getBody());

        // Identical payload + same Idempotency-Key -> 200 replay with identical ID & SHA-256
        MockHttpServletRequest replayReq = authedRequest("POST", "/documents", tenantAEditorToken);
        ResponseEntity<?> replayResp = controller.indexDocument(replayReq, "idem-key-100", payload);
        assertEquals(200, replayResp.getStatusCode().value());
        assertEquals("true", replayResp.getHeaders().getFirst("X-Idempotency-Replay"));
        SearchDocumentRecord replayedDoc =
                assertInstanceOf(SearchDocumentRecord.class, replayResp.getBody());
        assertEquals(firstDoc.id(), replayedDoc.id());
        assertEquals(firstDoc.contentSha256(), replayedDoc.contentSha256());

        // Divergent payload + same Idempotency-Key -> 409 conflict
        IndexDocumentRequest divergent =
                new IndexDocumentRequest(
                        "tenant-a",
                        "doc-idem-1",
                        "Tax Return 2026 AMENDED",
                        "Modified filing content",
                        List.of(0.2, 0.8, 0.1, -0.3),
                        List.of("tax", "2026"));
        MockHttpServletRequest conflictReq =
                authedRequest("POST", "/documents", tenantAEditorToken);
        ResponseEntity<?> conflictResp =
                controller.indexDocument(conflictReq, "idem-key-100", divergent);
        assertEquals(409, conflictResp.getStatusCode().value());
    }

    @Test
    void enforcesOptimisticLockingPatchStaleVersion409() {
        SearchDocumentRecord created =
                indexDoc(
                        tenantAEditorToken,
                        "idem-lock-1",
                        "doc-lock",
                        "Draft Contract v1",
                        "Initial clause terms",
                        List.of(0.5, 0.5, 0.0, 0.0),
                        List.of("legal"));
        assertEquals(1L, created.version());

        // Valid PATCH with expectedVersion=1 -> succeeds and increments version to 2
        MockHttpServletRequest patch1Req =
                authedRequest("PATCH", "/documents/" + created.id(), tenantAEditorToken);
        UpdateDocumentRequest patch1 =
                new UpdateDocumentRequest(
                        "tenant-a",
                        "Signed Contract v2",
                        "Updated final clause terms",
                        List.of(0.6, 0.4, 0.0, 0.0),
                        List.of("legal", "signed"),
                        1L);
        ResponseEntity<?> patch1Resp = controller.updateDocument(patch1Req, created.id(), patch1);
        assertEquals(200, patch1Resp.getStatusCode().value());
        SearchDocumentRecord updated =
                assertInstanceOf(SearchDocumentRecord.class, patch1Resp.getBody());
        assertEquals(2L, updated.version());
        assertEquals("Signed Contract v2", updated.title());

        // Stale PATCH with expectedVersion=1 -> 409 VERSION_CONFLICT
        MockHttpServletRequest staleReq =
                authedRequest("PATCH", "/documents/" + created.id(), tenantAEditorToken);
        UpdateDocumentRequest stalePatch =
                new UpdateDocumentRequest("tenant-a", "Stale Overwrite", null, null, null, 1L);
        ResponseEntity<?> staleResp = controller.updateDocument(staleReq, created.id(), stalePatch);
        assertEquals(409, staleResp.getStatusCode().value());
    }

    @Test
    void cascadingDeleteExcludesDocumentAndRetainsImmutableUsageLedger() {
        SearchDocumentRecord created =
                indexDoc(
                        tenantAEditorToken,
                        "idem-del-1",
                        "doc-delete-me",
                        "Ephemeral Compliance Audit",
                        "ephemeral compliance audit record to be deleted",
                        List.of(0.7, 0.3, 0.0, 0.0),
                        List.of("audit"));

        MockHttpServletRequest deleteReq =
                authedRequest("DELETE", "/documents/" + created.id(), tenantAEditorToken);
        ResponseEntity<?> deleteResp = controller.deleteDocument(deleteReq, created.id(), null);
        assertEquals(200, deleteResp.getStatusCode().value());

        // Subsequent GET returns 404 (no resurrection)
        MockHttpServletRequest getReq =
                authedRequest("GET", "/documents/" + created.id(), tenantAEditorToken);
        ResponseEntity<?> getResp = controller.getDocument(getReq, created.id(), null);
        assertEquals(404, getResp.getStatusCode().value());

        // Search excludes deleted document
        MockHttpServletRequest queryReq = authedRequest("POST", "/query", tenantAEditorToken);
        HybridQueryRequest query =
                new HybridQueryRequest(
                        "tenant-a",
                        "ephemeral compliance audit",
                        List.of(0.7, 0.3, 0.0, 0.0),
                        5,
                        60,
                        1.0,
                        1.0,
                        null);
        ResponseEntity<?> queryResp = controller.hybridQuery(queryReq, query);
        assertEquals(200, queryResp.getStatusCode().value());
        HybridSearchResponse searchBody =
                assertInstanceOf(HybridSearchResponse.class, queryResp.getBody());
        assertTrue(searchBody.hits().isEmpty());

        // Immutable usage ledger retains INDEX_DOCUMENT, DELETE_DOCUMENT, and HYBRID_QUERY entries
        MockHttpServletRequest usageReq = authedRequest("GET", "/usage", tenantAEditorToken);
        ResponseEntity<?> usageResp = controller.listUsage(usageReq, null);
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageResp.getBody();
        assertNotNull(usageBody);
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> entries = (List<UsageLedgerRecord>) usageBody.get("entries");
        assertTrue(entries.size() >= 3);
        assertTrue(entries.stream().anyMatch(e -> "INDEX_DOCUMENT".equals(e.operation())));
        assertTrue(entries.stream().anyMatch(e -> "DELETE_DOCUMENT".equals(e.operation())));
        assertTrue(entries.stream().anyMatch(e -> "HYBRID_QUERY".equals(e.operation())));
    }

    @Test
    void enforcesRateLimit429AndReturnsSseEmitterOnStreamEndpoint() {
        // Verify SSE endpoint returns an SseEmitter
        MockHttpServletRequest streamReq = authedRequest("GET", "/stream", tenantAViewerToken);
        ResponseEntity<?> streamResp = controller.streamCheckpoints(streamReq, null);
        assertEquals(200, streamResp.getStatusCode().value());
        assertEquals("no-store", streamResp.getHeaders().getCacheControl());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());

        // Dedicated tight-bucket controller to verify deterministic 429 rate limiting
        R24HybridSearchService tightService =
                new R24HybridSearchService(repository, Clock.systemUTC(), 2, 0.01);
        R24HybridSearchController tightController =
                new R24HybridSearchController(authGuard, tightService);

        MockHttpServletRequest req1 = authedRequest("GET", "/documents", tenantAViewerToken);
        MockHttpServletRequest req2 = authedRequest("GET", "/documents", tenantAViewerToken);
        MockHttpServletRequest req3 = authedRequest("GET", "/documents", tenantAViewerToken);

        assertEquals(200, tightController.listDocuments(req1, null).getStatusCode().value());
        assertEquals(200, tightController.listDocuments(req2, null).getStatusCode().value());

        ResponseEntity<?> limitedResp = tightController.listDocuments(req3, null);
        assertEquals(429, limitedResp.getStatusCode().value());
        assertNotNull(limitedResp.getHeaders().getFirst("Retry-After"));
        assertEquals("no-store", limitedResp.getHeaders().getCacheControl());
    }

    @Test
    void circuitBreakerEntersLexicalOnlyFallbackAfterFiveVectorFailures() {
        indexDoc(
                tenantAEditorToken,
                "idem-cb-1",
                "doc-cb-1",
                "Resilient Search Engine",
                "resilient lexical bm25 fallback search adapter",
                List.of(1.0, 0.0, 0.0, 0.0),
                List.of("ops"));

        // Trigger 5 vector dimension-mismatch failures within 30s to open tenant-a circuit breaker
        for (int i = 0; i < 5; i++) {
            MockHttpServletRequest badDimReq = authedRequest("POST", "/query", tenantAViewerToken);
            HybridQueryRequest badDimQuery =
                    new HybridQueryRequest(
                            "tenant-a",
                            "resilient lexical fallback",
                            List.of(1.0, 0.0), // 2 dims vs stored 4 dims -> triggers vector failure
                            5,
                            60,
                            1.0,
                            1.0,
                            null);
            ResponseEntity<?> resp = controller.hybridQuery(badDimReq, badDimQuery);
            assertEquals(200, resp.getStatusCode().value());
            HybridSearchResponse body =
                    assertInstanceOf(HybridSearchResponse.class, resp.getBody());
            assertTrue(body.degradedFallbackUsed());
            assertEquals("LEXICAL_ONLY_FALLBACK", body.searchMode());
            assertEquals(1, body.hits().size());
        }

        assertTrue(service.isCircuitOpen("tenant-a"));
        assertFalse(service.isCircuitOpen("tenant-b"));

        // Even a valid 4-dim query now short-circuits cleanly to lexical-only fallback while open
        MockHttpServletRequest openReq = authedRequest("POST", "/query", tenantAViewerToken);
        HybridQueryRequest validQuery =
                new HybridQueryRequest(
                        "tenant-a",
                        "resilient lexical fallback",
                        List.of(1.0, 0.0, 0.0, 0.0),
                        5,
                        60,
                        1.0,
                        1.0,
                        null);
        ResponseEntity<?> fallbackResp = controller.hybridQuery(openReq, validQuery);
        assertEquals(200, fallbackResp.getStatusCode().value());
        HybridSearchResponse fallbackBody =
                assertInstanceOf(HybridSearchResponse.class, fallbackResp.getBody());
        assertTrue(fallbackBody.degradedFallbackUsed());
        assertEquals("LEXICAL_ONLY_FALLBACK", fallbackBody.searchMode());
        assertEquals("doc-cb-1", fallbackBody.hits().get(0).documentId());
    }

    private SearchDocumentRecord indexDoc(
            String bearerToken,
            String idempotencyKey,
            String documentId,
            String title,
            String contentText,
            List<Double> embedding,
            List<String> tags) {
        MockHttpServletRequest req = authedRequest("POST", "/documents", bearerToken);
        IndexDocumentRequest body =
                new IndexDocumentRequest(null, documentId, title, contentText, embedding, tags);
        ResponseEntity<?> resp = controller.indexDocument(req, idempotencyKey, body);
        assertEquals(201, resp.getStatusCode().value());
        return assertInstanceOf(SearchDocumentRecord.class, resp.getBody());
    }

    private static MockHttpServletRequest authedRequest(
            String method, String uri, String bearerToken) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.addHeader("Authorization", "Bearer " + bearerToken);
        req.addHeader("X-Correlation-Id", "corr-test-" + method.toLowerCase());
        return req;
    }
}
