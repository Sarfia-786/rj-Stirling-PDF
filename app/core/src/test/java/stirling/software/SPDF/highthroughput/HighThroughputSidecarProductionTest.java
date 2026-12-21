package stirling.software.SPDF.highthroughput;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.highthroughput.HighThroughputModels.CheckpointUpdateRequest;
import stirling.software.SPDF.highthroughput.HighThroughputModels.DagNode;
import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;
import stirling.software.SPDF.highthroughput.HighThroughputModels.SidecarJobRecord;
import stirling.software.SPDF.highthroughput.HighThroughputModels.TenantUsageSnapshot;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;

import tools.jackson.databind.ObjectMapper;

class HighThroughputSidecarProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private HighThroughputSidecarService service;
    private HighThroughputSidecarController controller;
    private String samplePdfBase64;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        byte[] key = "r43-f01-test-signing-key-32bytes!".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(key, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        HighThroughputRepository repo =
                new HighThroughputRepository((javax.sql.DataSource) null, mapper);
        service = new HighThroughputSidecarService(repo, mapper, key);
        controller = new HighThroughputSidecarController(service, authGuard);

        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.addPage(new PDPage());
            doc.save(baos);
            samplePdfBase64 = Base64.getEncoder().encodeToString(baos.toByteArray());
        }
    }

    @Test
    void executesMultiNodeDagWithIdempotentReplayAuditChainAndCascadeDelete() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-a", Set.of("OPERATOR"), Duration.ofHours(1));
        MockHttpServletRequest req = authReq(token);

        ExecutePipelineRequest payload =
                new ExecutePipelineRequest(
                        null,
                        List.of(
                                new DagNode("n1", "rotate-pages", List.of(), Map.of("angle", 90)),
                                new DagNode("n2", "strip-metadata", List.of("n1"), Map.of())),
                        samplePdfBase64,
                        Map.of());

        ResponseEntity<?> first = controller.submitJob(req, "idem-f01-1", payload);
        assertEquals(200, first.getStatusCode().value());
        SidecarJobRecord rec = assertInstanceOf(SidecarJobRecord.class, first.getBody());
        assertEquals(List.of("n1", "n2"), rec.executionOrder());
        assertEquals(2, rec.auditTrail().size());
        assertTrue(service.verifyOutputHmac("tenant-a", rec.outputSha256(), rec.outputHmac()));
        assertTrue(service.listCatalog().size() >= 50);

        ResponseEntity<?> replay = controller.submitJob(req, "idem-f01-1", payload);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(rec.id(), ((SidecarJobRecord) replay.getBody()).id());

        ResponseEntity<?> divergent =
                controller.submitJob(
                        req,
                        "idem-f01-1",
                        new ExecutePipelineRequest(
                                "compress-pdf", null, samplePdfBase64, Map.of()));
        assertEquals(409, divergent.getStatusCode().value());

        ResponseEntity<?> checkpointOk =
                controller.updateCheckpoint(
                        req, rec.id(), new CheckpointUpdateRequest(1L, "ARCHIVED", "done"));
        assertEquals(200, checkpointOk.getStatusCode().value());
        assertEquals(2L, ((SidecarJobRecord) checkpointOk.getBody()).version());

        ResponseEntity<?> staleLock =
                controller.updateCheckpoint(
                        req, rec.id(), new CheckpointUpdateRequest(1L, "CANCELLED", "stale"));
        assertEquals(409, staleLock.getStatusCode().value());

        ResponseEntity<?> streamResp = controller.streamJob(req, rec.id());
        assertEquals(200, streamResp.getStatusCode().value());

        ResponseEntity<?> usageResp = controller.getUsage(req);
        TenantUsageSnapshot usage =
                assertInstanceOf(TenantUsageSnapshot.class, usageResp.getBody());
        assertEquals(1L, usage.totalJobsExecuted());
        assertEquals(2L, usage.totalDagNodesExecuted());

        ResponseEntity<?> deleted = controller.deleteJob(req, rec.id());
        assertEquals(204, deleted.getStatusCode().value());
        assertEquals(404, controller.getJob(req, rec.id()).getStatusCode().value());
    }

    @Test
    void enforcesFailClosedAuthCrossTenantIsolationCycleRejectionAndPerTenantDegradedMode()
            throws Exception {
        MockHttpServletRequest unauth = new MockHttpServletRequest();
        unauth.addHeader("X-Tenant-Id", "tenant-a");
        assertEquals(401, controller.listCatalog(unauth).getStatusCode().value());

        String viewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
        assertEquals(
                403,
                controller
                        .submitJob(
                                authReq(viewerToken),
                                "idem-v",
                                new ExecutePipelineRequest(
                                        "rotate-pages", null, samplePdfBase64, Map.of()))
                        .getStatusCode()
                        .value());

        String adminA =
                tokenCodec.issueBearerToken(
                        "tenant-a", "admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        String opB =
                tokenCodec.issueBearerToken(
                        "tenant-b", "op-b", Set.of("OPERATOR"), Duration.ofHours(1));

        MockHttpServletRequest mismatched = authReq(adminA);
        mismatched.addHeader("X-Tenant-Id", "tenant-b");
        assertEquals(403, controller.listCatalog(mismatched).getStatusCode().value());

        ExecutePipelineRequest cyclic =
                new ExecutePipelineRequest(
                        null,
                        List.of(
                                new DagNode("a", "rotate-pages", List.of("b"), Map.of()),
                                new DagNode("b", "strip-metadata", List.of("a"), Map.of())),
                        samplePdfBase64,
                        Map.of());
        assertEquals(
                400,
                controller.submitJob(authReq(adminA), "idem-cyc", cyclic).getStatusCode().value());

        assertEquals(
                200, controller.toggleDegradedMode(authReq(adminA), true).getStatusCode().value());
        SidecarJobRecord recA =
                (SidecarJobRecord)
                        controller
                                .submitJob(
                                        authReq(adminA),
                                        "idem-deg-a",
                                        new ExecutePipelineRequest(
                                                "rotate-pages", null, samplePdfBase64, Map.of()))
                                .getBody();
        SidecarJobRecord recB =
                (SidecarJobRecord)
                        controller
                                .submitJob(
                                        authReq(opB),
                                        "idem-deg-b",
                                        new ExecutePipelineRequest(
                                                "rotate-pages", null, samplePdfBase64, Map.of()))
                                .getBody();
        assertTrue(recA.degradedFallbackUsed());
        assertFalse(recB.degradedFallbackUsed());
        try (PDDocument output =
                Loader.loadPDF(service.getJobArtifact("tenant-a", recA.id()).orElseThrow())) {
            assertEquals(90, output.getPage(0).getRotation());
        }

        assertEquals(404, controller.getJob(authReq(opB), recA.id()).getStatusCode().value());
    }

    @Test
    void doesNotReportUnsupportedOperationsAsCompleted() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "operator", Set.of("OPERATOR"), Duration.ofHours(1));
        ExecutePipelineRequest request =
                new ExecutePipelineRequest("merge-pdfs", null, samplePdfBase64, Map.of());
        assertEquals(
                400,
                controller
                        .submitJob(authReq(token), "idem-unsupported", request)
                        .getStatusCode()
                        .value());
    }

    private static MockHttpServletRequest authReq(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }
}
