package stirling.software.SPDF.r24export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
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
import stirling.software.SPDF.r24export.R24ExportModels.CreateExportJobRequest;
import stirling.software.SPDF.r24export.R24ExportModels.ExportJobRecord;
import stirling.software.SPDF.r24export.R24ExportModels.UpdateExportStatusRequest;
import stirling.software.SPDF.r24export.R24ExportModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R24ExportProductionTest {

    private static final String TEST_SECRET =
            "stirling-r24-production-test-hmac-secret-key-2026-abcdef";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R24ExportRepository repository;
    private R24ExportService service;
    private R24ExportController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R24ExportRepository();
        service = new R24ExportService(repository, objectMapper, Clock.systemUTC(), 100, 10.0);
        controller = new R24ExportController(service, authGuard);
    }

    private MockHttpServletRequest authRequest(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(
                        method,
                        "/api/v2/rj_stirling_pdf/r01-deterministic-pdf-branded-report-export");
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeadersWith401() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/document-exports");
        ResponseEntity<?> unauthResp = controller.listExportJobs(unauth, null);
        assertEquals(401, unauthResp.getStatusCode().value());
        assertTrue(String.valueOf(unauthResp.getHeaders().getCacheControl()).contains("no-store"));

        MockHttpServletRequest spoofed =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/document-exports");
        spoofed.addHeader("X-Tenant-Id", "tenant-a");
        spoofed.addHeader("X-User-Id", "admin-user");
        spoofed.addHeader("X-Roles", "ADMIN");
        CreateExportJobRequest body =
                new CreateExportJobRequest(
                        "idem-spoof",
                        "quarterly-report",
                        "PDF_A3B",
                        "acme-brand",
                        "PDF/A-3b",
                        Map.of("title", "Q4"),
                        2);
        ResponseEntity<?> spoofResp = controller.createExportJob(spoofed, null, null, body);
        assertEquals(401, spoofResp.getStatusCode().value());
    }

    @Test
    void rejectsCrossTenantHeaderMismatchAndViewerWriteWith403() {
        MockHttpServletRequest viewerPost =
                authRequest("POST", "tenant-a", "viewer-1", Set.of("VIEWER"));
        CreateExportJobRequest body =
                new CreateExportJobRequest(
                        "idem-viewer",
                        "exec-brief",
                        "BRANDED_PDF",
                        "acme-brand",
                        null,
                        Map.of("title", "Read Only"),
                        1);
        ResponseEntity<?> viewerResp = controller.createExportJob(viewerPost, null, null, body);
        assertEquals(403, viewerResp.getStatusCode().value());

        MockHttpServletRequest crossTenantHeader =
                authRequest("GET", "tenant-a", "admin-1", Set.of("ADMIN"));
        crossTenantHeader.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<?> crossResp = controller.listExportJobs(crossTenantHeader, null);
        assertEquals(403, crossResp.getStatusCode().value());

        MockHttpServletRequest crossTenantParam =
                authRequest("GET", "tenant-a", "admin-1", Set.of("ADMIN"));
        ResponseEntity<?> paramResp = controller.listExportJobs(crossTenantParam, "tenant-b");
        assertEquals(403, paramResp.getStatusCode().value());
    }

    @Test
    void producesDeterministicHtmlIdenticalSha256AndEscapesXssAndSsrfPayloads() {
        Map<String, Object> ast1 = new LinkedHashMap<>();
        ast1.put("title", "<script>alert('xss')</script>");
        ast1.put("embed", "<iframe src=\"http://169.254.169.254/latest/meta-data/\"></iframe>");
        ast1.put("sections", List.of("Intro", "Financials"));

        Map<String, Object> ast2 = new LinkedHashMap<>();
        ast2.put("sections", List.of("Intro", "Financials"));
        ast2.put("embed", "<iframe src=\"http://169.254.169.254/latest/meta-data/\"></iframe>");
        ast2.put("title", "<script>alert('xss')</script>");

        MockHttpServletRequest req1 = authRequest("POST", "tenant-a", "user-1", Set.of("EDITOR"));
        MockHttpServletRequest req2 = authRequest("POST", "tenant-a", "user-1", Set.of("EDITOR"));

        ResponseEntity<?> resp1 =
                controller.createExportJob(
                        req1,
                        null,
                        null,
                        new CreateExportJobRequest(
                                "idem-det-1",
                                "board-pack",
                                "PDF_A3B",
                                "signet-enterprise",
                                "PDF/A-3b",
                                ast1,
                                4));
        ResponseEntity<?> resp2 =
                controller.createExportJob(
                        req2,
                        null,
                        null,
                        new CreateExportJobRequest(
                                "idem-det-2",
                                "board-pack",
                                "PDF_A3B",
                                "signet-enterprise",
                                "PDF/A-3b",
                                ast2,
                                4));

        assertEquals(201, resp1.getStatusCode().value());
        assertEquals(201, resp2.getStatusCode().value());
        ExportJobRecord job1 = (ExportJobRecord) resp1.getBody();
        ExportJobRecord job2 = (ExportJobRecord) resp2.getBody();
        assertNotNull(job1);
        assertNotNull(job2);
        assertEquals(64, job1.renderedHtmlSha256().length());
        assertEquals(job1.renderedHtmlSha256(), job2.renderedHtmlSha256());
        assertEquals(job1.renderedHtml(), job2.renderedHtml());
        assertFalse(job1.renderedHtml().contains("<script>"));
        assertFalse(job1.renderedHtml().contains("<iframe"));
        assertTrue(job1.renderedHtml().contains("&lt;script&gt;"));
        assertTrue(job1.renderedHtml().contains("&lt;iframe"));
    }

    @Test
    void rejectsInvalidExportFormatWith400() {
        MockHttpServletRequest req = authRequest("POST", "tenant-a", "user-1", Set.of("ADMIN"));
        CreateExportJobRequest badFormat =
                new CreateExportJobRequest(
                        "idem-bad-format",
                        "invoice",
                        "RAW_HTML_UNSAFE",
                        "acme",
                        null,
                        Map.of("amount", 100),
                        1);
        ResponseEntity<?> resp = controller.createExportJob(req, null, null, badFormat);
        assertEquals(400, resp.getStatusCode().value());
    }

    @Test
    void enforcesValidStatusProgressionAndRejectsInvalidJumpWith409() {
        MockHttpServletRequest createReq =
                authRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> createdResp =
                controller.createExportJob(
                        createReq,
                        null,
                        null,
                        new CreateExportJobRequest(
                                "idem-sm-1",
                                "audit-report",
                                "PDF_A2B",
                                "acme",
                                "PDF/A-2b",
                                Map.of("audit", "pass"),
                                3));
        assertEquals(201, createdResp.getStatusCode().value());
        ExportJobRecord created = (ExportJobRecord) createdResp.getBody();
        assertNotNull(created);
        assertEquals("QUEUED", created.jobStatus());
        assertEquals(1L, created.version());

        // Invalid direct jump QUEUED -> COMPLETED must return 409
        MockHttpServletRequest badJumpReq =
                authRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> badJumpResp =
                controller.updateExportStatus(
                        badJumpReq,
                        created.id(),
                        null,
                        new UpdateExportStatusRequest("COMPLETED", 1L, 3, 25L, false, null));
        assertEquals(409, badJumpResp.getStatusCode().value());

        // Valid transition QUEUED -> RENDERING
        MockHttpServletRequest renderReq =
                authRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> renderResp =
                controller.updateExportStatus(
                        renderReq,
                        created.id(),
                        null,
                        new UpdateExportStatusRequest("RENDERING", 1L, 3, 10L, false, null));
        assertEquals(200, renderResp.getStatusCode().value());
        ExportJobRecord rendering = (ExportJobRecord) renderResp.getBody();
        assertNotNull(rendering);
        assertEquals("RENDERING", rendering.jobStatus());
        assertEquals(2L, rendering.version());

        // Valid transition RENDERING -> COMPLETED
        MockHttpServletRequest completeReq =
                authRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> completeResp =
                controller.updateExportStatus(
                        completeReq,
                        created.id(),
                        null,
                        new UpdateExportStatusRequest("COMPLETED", 2L, 3, 42L, false, null));
        assertEquals(200, completeResp.getStatusCode().value());
        ExportJobRecord completed = (ExportJobRecord) completeResp.getBody();
        assertNotNull(completed);
        assertEquals("COMPLETED", completed.jobStatus());
        assertEquals(3L, completed.version());

        // Invalid transition COMPLETED -> RENDERING must return 409
        MockHttpServletRequest reopenReq =
                authRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> reopenResp =
                controller.updateExportStatus(
                        reopenReq,
                        created.id(),
                        null,
                        new UpdateExportStatusRequest("RENDERING", 3L, 3, 50L, false, null));
        assertEquals(409, reopenResp.getStatusCode().value());
    }

    @Test
    void supportsIdempotencyReplayAndRejectsDivergentPayloadWith409() {
        CreateExportJobRequest initial =
                new CreateExportJobRequest(
                        "idem-replay-key",
                        "monthly-statement",
                        "BRANDED_PDF",
                        "fin-brand",
                        null,
                        Map.of("month", "2026-12"),
                        5);

        MockHttpServletRequest req1 = authRequest("POST", "tenant-a", "user-1", Set.of("EDITOR"));
        ResponseEntity<?> first = controller.createExportJob(req1, null, null, initial);
        assertEquals(201, first.getStatusCode().value());
        ExportJobRecord job1 = (ExportJobRecord) first.getBody();
        assertNotNull(job1);

        // Identical payload + same idempotency key -> 200 OK replay
        MockHttpServletRequest req2 = authRequest("POST", "tenant-a", "user-1", Set.of("EDITOR"));
        ResponseEntity<?> replay = controller.createExportJob(req2, null, null, initial);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotent-Replay"));
        ExportJobRecord replayedJob = (ExportJobRecord) replay.getBody();
        assertNotNull(replayedJob);
        assertEquals(job1.id(), replayedJob.id());

        // Divergent payload + same idempotency key -> 409 IDEMPOTENCY_CONFLICT
        CreateExportJobRequest divergent =
                new CreateExportJobRequest(
                        "idem-replay-key",
                        "monthly-statement",
                        "BRANDED_PDF",
                        "fin-brand",
                        null,
                        Map.of("month", "2027-01"),
                        5);
        MockHttpServletRequest req3 = authRequest("POST", "tenant-a", "user-1", Set.of("EDITOR"));
        ResponseEntity<?> conflict = controller.createExportJob(req3, null, null, divergent);
        assertEquals(409, conflict.getStatusCode().value());
    }

    @Test
    void enforcesOptimisticLockingVersionConflictWith409() {
        MockHttpServletRequest createReq =
                authRequest("POST", "tenant-a", "user-1", Set.of("ADMIN"));
        ExportJobRecord created =
                (ExportJobRecord)
                        controller
                                .createExportJob(
                                        createReq,
                                        null,
                                        null,
                                        new CreateExportJobRequest(
                                                "idem-lock-1",
                                                "contract",
                                                "PDF_A3B",
                                                "legal",
                                                "PDF/A-3b",
                                                Map.of("clause", "A1"),
                                                2))
                                .getBody();
        assertNotNull(created);

        // Advance to version 2
        MockHttpServletRequest advanceReq =
                authRequest("PATCH", "tenant-a", "user-1", Set.of("ADMIN"));
        ResponseEntity<?> advanceResp =
                controller.updateExportStatus(
                        advanceReq,
                        created.id(),
                        null,
                        new UpdateExportStatusRequest("RENDERING", 1L, 2, 15L, false, null));
        assertEquals(200, advanceResp.getStatusCode().value());

        // Stale expectedVersion=1 must return 409 VERSION_CONFLICT
        MockHttpServletRequest staleReq =
                authRequest("PATCH", "tenant-a", "user-1", Set.of("ADMIN"));
        ResponseEntity<?> staleResp =
                controller.updateExportStatus(
                        staleReq,
                        created.id(),
                        null,
                        new UpdateExportStatusRequest("COMPLETED", 1L, 2, 30L, false, null));
        assertEquals(409, staleResp.getStatusCode().value());
    }

    @Test
    void cascadingDeleteRemovesEventsWhilePreservingImmutableUsageLedger() {
        MockHttpServletRequest createReq =
                authRequest("POST", "tenant-a", "admin-1", Set.of("ADMIN"));
        ExportJobRecord created =
                (ExportJobRecord)
                        controller
                                .createExportJob(
                                        createReq,
                                        null,
                                        null,
                                        new CreateExportJobRequest(
                                                "idem-cascade-1",
                                                "tax-summary",
                                                "PDF_A3B",
                                                "corp",
                                                "PDF/A-3b",
                                                Map.of("year", 2026),
                                                6))
                                .getBody();
        assertNotNull(created);
        assertFalse(service.listEventsForJob("tenant-a", created.id()).isEmpty());

        MockHttpServletRequest delReq =
                authRequest("DELETE", "tenant-a", "admin-1", Set.of("ADMIN"));
        ResponseEntity<?> delResp = controller.deleteExportJob(delReq, created.id(), null);
        assertEquals(204, delResp.getStatusCode().value());

        // Job and cascading events are removed
        MockHttpServletRequest getReq = authRequest("GET", "tenant-a", "admin-1", Set.of("ADMIN"));
        assertEquals(
                404, controller.getExportJob(getReq, created.id(), null).getStatusCode().value());
        assertTrue(service.listEventsForJob("tenant-a", created.id()).isEmpty());

        // Immutable usage ledger still preserves the usage entry
        MockHttpServletRequest usageReq =
                authRequest("GET", "tenant-a", "admin-1", Set.of("VIEWER"));
        ResponseEntity<?> usageResp = controller.listUsageLedger(usageReq, null);
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usage = (List<UsageLedgerRecord>) usageResp.getBody();
        assertNotNull(usage);
        assertEquals(1, usage.size());
        assertEquals(created.id(), usage.get(0).jobId());
    }

    @Test
    void enforcesPerTenantRateLimitWith429AndProvidesSseEmitter() {
        service.configureRateLimitForTesting(2, 0.0);

        MockHttpServletRequest req1 = authRequest("GET", "tenant-rate", "u1", Set.of("VIEWER"));
        MockHttpServletRequest req2 = authRequest("GET", "tenant-rate", "u1", Set.of("VIEWER"));
        MockHttpServletRequest req3 = authRequest("GET", "tenant-rate", "u1", Set.of("VIEWER"));

        assertEquals(200, controller.listExportJobs(req1, null).getStatusCode().value());
        assertEquals(200, controller.listExportJobs(req2, null).getStatusCode().value());
        ResponseEntity<?> limited = controller.listExportJobs(req3, null);
        assertEquals(429, limited.getStatusCode().value());
        assertNotNull(limited.getHeaders().getFirst("Retry-After"));

        // Separate tenant is unaffected and can subscribe to SSE stream
        MockHttpServletRequest streamReq =
                authRequest("GET", "tenant-other", "u2", Set.of("VIEWER"));
        SseEmitter emitter = controller.streamEvents(streamReq, null);
        assertNotNull(emitter);
    }

    @Test
    void opensPerTenantCircuitBreakerAfterFiveRenderFailuresWithin30Seconds() {
        for (int i = 0; i < 5; i++) {
            MockHttpServletRequest createReq =
                    authRequest("POST", "tenant-cb", "op-1", Set.of("OPERATOR"));
            ExportJobRecord job =
                    (ExportJobRecord)
                            controller
                                    .createExportJob(
                                            createReq,
                                            null,
                                            null,
                                            new CreateExportJobRequest(
                                                    "idem-cb-" + i,
                                                    "report",
                                                    "PDF_A3B",
                                                    "brand",
                                                    null,
                                                    Map.of("idx", i),
                                                    1))
                                    .getBody();
            assertNotNull(job);
            controller.updateExportStatus(
                    authRequest("PATCH", "tenant-cb", "op-1", Set.of("OPERATOR")),
                    job.id(),
                    null,
                    new UpdateExportStatusRequest("RENDERING", 1L, 1, 5L, false, null));
            controller.updateExportStatus(
                    authRequest("PATCH", "tenant-cb", "op-1", Set.of("OPERATOR")),
                    job.id(),
                    null,
                    new UpdateExportStatusRequest("FAILED", 2L, 1, 10L, false, "render crash"));
        }

        assertTrue(service.isCircuitOpen("tenant-cb"));
        assertFalse(service.isCircuitOpen("tenant-healthy"));

        // Subsequent job in tripped tenant is created in degraded mode
        ExportJobRecord degradedJob =
                (ExportJobRecord)
                        controller
                                .createExportJob(
                                        authRequest(
                                                "POST", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                        null,
                                        null,
                                        new CreateExportJobRequest(
                                                "idem-cb-after",
                                                "report",
                                                "BRANDED_PDF",
                                                "brand",
                                                null,
                                                Map.of("after", true),
                                                1))
                                .getBody();
        assertNotNull(degradedJob);
        assertTrue(degradedJob.degradedMode());
    }
}
