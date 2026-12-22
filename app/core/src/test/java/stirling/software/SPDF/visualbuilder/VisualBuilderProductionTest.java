package stirling.software.SPDF.visualbuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.ApplyDeltaRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.CompactPipelineRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.CreatePipelineRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.DegradedModeRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.DegradedModeResponse;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineAuditEntry;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineDelta;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineEdge;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineEventEnvelope;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineNode;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineRecord;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineUsageSummary;

import tools.jackson.databind.ObjectMapper;

class VisualBuilderProductionTest {

    private static final byte[] SIGNING_KEY =
            "stirling-r43-f03-production-test-hmac-secret-key-2026"
                    .getBytes(StandardCharsets.UTF_8);

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private VisualBuilderRepository repository;
    private VisualBuilderService service;
    private VisualBuilderController controller;

    private String tenantAEditorToken;
    private String tenantAAdminToken;
    private String tenantAViewerToken;
    private String tenantBEditorToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(SIGNING_KEY, objectMapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new VisualBuilderRepository();
        service = new VisualBuilderService(repository, objectMapper);
        controller = new VisualBuilderController(authGuard, service);

        tenantAEditorToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-a-editor", Set.of("EDITOR"), Duration.ofMinutes(30));
        tenantAAdminToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-a-admin", Set.of("ADMIN"), Duration.ofMinutes(30));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-a-viewer", Set.of("VIEWER"), Duration.ofMinutes(30));
        tenantBEditorToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user-b-editor", Set.of("EDITOR"), Duration.ofMinutes(30));
    }

    @Test
    void createReplayDeltaCompactAuditSseDeleteAndUsageLifecycle() {
        CreatePipelineRequest createReq =
                new CreatePipelineRequest(
                        "Invoice DAG",
                        List.of(
                                new PipelineNode(
                                        "n2", "pdf.compress", Map.of("level", 2), 300, 100),
                                new PipelineNode(
                                        "n1", "pdf.merge", Map.of("bookmarks", true), 80, 100)),
                        List.of(new PipelineEdge("e1", "n1", "n2", "onSuccess")),
                        Map.of("team", "finance"));

        ResponseEntity<?> createResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken), "idem-create-1", createReq);
        assertEquals(HttpStatus.CREATED, createResp.getStatusCode());
        assertEquals("false", createResp.getHeaders().getFirst("X-Idempotency-Replayed"));
        PipelineRecord created = (PipelineRecord) createResp.getBody();
        assertNotNull(created);
        assertEquals("tenant-a", created.tenantId());
        assertEquals(1L, created.version());
        assertEquals(1L, created.lamportClock());
        assertEquals(64, created.payloadSha256().length());
        assertEquals(64, created.auditChecksum().length());
        assertFalse(created.degradedFallbackUsed());
        assertEquals("n1", created.nodes().get(0).nodeId());
        assertEquals("n2", created.nodes().get(1).nodeId());

        ResponseEntity<?> replayResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken), "idem-create-1", createReq);
        assertEquals(HttpStatus.OK, replayResp.getStatusCode());
        assertEquals("true", replayResp.getHeaders().getFirst("X-Idempotency-Replayed"));
        PipelineRecord replayed = (PipelineRecord) replayResp.getBody();
        assertNotNull(replayed);
        assertEquals(created.id(), replayed.id());
        assertEquals(created.auditChecksum(), replayed.auditChecksum());

        ApplyDeltaRequest deltaReq =
                new ApplyDeltaRequest(
                        1L,
                        List.of(
                                new PipelineDelta(
                                        "d2",
                                        5L,
                                        "ADD_EDGE",
                                        null,
                                        new PipelineEdge("e2", "n2", "n3", "always"),
                                        ""),
                                new PipelineDelta(
                                        "d1",
                                        5L,
                                        "UPSERT_NODE",
                                        new PipelineNode(
                                                "n3", "pdf.ocr", Map.of("lang", "eng"), 520, 100),
                                        null,
                                        "")));
        ResponseEntity<?> deltaResp =
                controller.applyDeltas(bearerRequest(tenantAEditorToken), created.id(), deltaReq);
        assertEquals(HttpStatus.OK, deltaResp.getStatusCode());
        PipelineRecord afterDelta = (PipelineRecord) deltaResp.getBody();
        assertNotNull(afterDelta);
        assertEquals(2L, afterDelta.version());
        assertEquals(6L, afterDelta.lamportClock());
        assertEquals(3, afterDelta.nodes().size());
        assertEquals(2, afterDelta.edges().size());
        assertNotEquals(created.auditChecksum(), afterDelta.auditChecksum());

        ResponseEntity<?> compactResp =
                controller.compactPipeline(
                        bearerRequest(tenantAEditorToken),
                        created.id(),
                        new CompactPipelineRequest(2L));
        assertEquals(HttpStatus.OK, compactResp.getStatusCode());
        PipelineRecord compacted = (PipelineRecord) compactResp.getBody();
        assertNotNull(compacted);
        assertEquals("COMPACTED", compacted.state());
        assertEquals(3L, compacted.version());
        assertEquals(7L, compacted.lamportClock());
        assertNotNull(compacted.snapshotJson());

        assertTrue(service.verifyAuditChain("tenant-a", created.id()));
        List<PipelineAuditEntry> auditEntries = service.getAuditTrail("tenant-a", created.id());
        assertEquals(3, auditEntries.size());
        assertEquals(auditEntries.get(0).entryChecksum(), auditEntries.get(1).prevChecksum());
        assertEquals(auditEntries.get(1).entryChecksum(), auditEntries.get(2).prevChecksum());
        assertEquals(compacted.auditChecksum(), auditEntries.get(2).entryChecksum());

        ResponseEntity<?> streamResp =
                controller.streamPipeline(bearerRequest(tenantAViewerToken), created.id());
        assertEquals(HttpStatus.OK, streamResp.getStatusCode());
        assertTrue(streamResp.getBody() instanceof SseEmitter);
        List<PipelineEventEnvelope> events = service.getRecentEvents("tenant-a", created.id());
        assertFalse(events.isEmpty());
        assertEquals(VisualBuilderService.EVENT_TYPE, events.get(0).eventType());

        ResponseEntity<?> usageBeforeDelete =
                controller.getUsage(bearerRequest(tenantAViewerToken));
        assertEquals(HttpStatus.OK, usageBeforeDelete.getStatusCode());
        PipelineUsageSummary usageSummary = (PipelineUsageSummary) usageBeforeDelete.getBody();
        assertNotNull(usageSummary);
        assertEquals(1L, usageSummary.totalPipelinesCreated());
        assertEquals(1L, usageSummary.activePipelines());
        assertEquals(2L, usageSummary.totalDeltasApplied());
        assertEquals(1L, usageSummary.totalCompactions());
        assertEquals(3L, usageSummary.totalAuditEntries());

        ResponseEntity<?> deleteResp =
                controller.deletePipeline(bearerRequest(tenantAEditorToken), created.id());
        assertEquals(HttpStatus.NO_CONTENT, deleteResp.getStatusCode());

        ResponseEntity<?> getAfterDelete =
                controller.getPipeline(bearerRequest(tenantAViewerToken), created.id());
        assertEquals(HttpStatus.NOT_FOUND, getAfterDelete.getStatusCode());

        ResponseEntity<?> usageAfterDelete = controller.getUsage(bearerRequest(tenantAViewerToken));
        PipelineUsageSummary afterDeleteSummary = (PipelineUsageSummary) usageAfterDelete.getBody();
        assertNotNull(afterDeleteSummary);
        assertEquals(0L, afterDeleteSummary.activePipelines());
        assertEquals(1L, afterDeleteSummary.totalDeletes());
    }

    @Test
    void rejectsMissingAndInvalidTokensAndIgnoresSpoofedHeaders() {
        MockHttpServletRequest spoofedReq = new MockHttpServletRequest();
        spoofedReq.addHeader("X-Actor-Id", "spoofed-admin");
        spoofedReq.addHeader("X-User-Id", "spoofed-admin");
        spoofedReq.addHeader("X-Roles", "ADMIN,OWNER");

        ResponseEntity<?> missingAuthResp = controller.getUsage(spoofedReq);
        assertEquals(HttpStatus.UNAUTHORIZED, missingAuthResp.getStatusCode());

        MockHttpServletRequest badTokenReq = new MockHttpServletRequest();
        badTokenReq.addHeader("Authorization", "Bearer stirling_v2.invalid.signature");
        ResponseEntity<?> invalidAuthResp = controller.getUsage(badTokenReq);
        assertEquals(HttpStatus.UNAUTHORIZED, invalidAuthResp.getStatusCode());
    }

    @Test
    void enforcesCrossTenantIsolationHeaderMismatchAndRoleRbac() {
        CreatePipelineRequest createReq =
                new CreatePipelineRequest(
                        "Tenant A Pipeline",
                        List.of(new PipelineNode("n1", "pdf.merge", Map.of(), 10, 10)),
                        List.of(),
                        Map.of());

        ResponseEntity<?> viewerWriteResp =
                controller.createPipeline(
                        bearerRequest(tenantAViewerToken), "idem-viewer", createReq);
        assertEquals(HttpStatus.FORBIDDEN, viewerWriteResp.getStatusCode());

        MockHttpServletRequest mismatchedTenantHeaderReq = bearerRequest(tenantAEditorToken);
        mismatchedTenantHeaderReq.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<?> headerMismatchResp =
                controller.createPipeline(mismatchedTenantHeaderReq, "idem-mismatch", createReq);
        assertEquals(HttpStatus.FORBIDDEN, headerMismatchResp.getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken), "idem-tenant-a", createReq);
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        PipelineRecord created = (PipelineRecord) createdResp.getBody();
        assertNotNull(created);

        ResponseEntity<?> crossTenantGet =
                controller.getPipeline(bearerRequest(tenantBEditorToken), created.id());
        assertEquals(HttpStatus.FORBIDDEN, crossTenantGet.getStatusCode());

        ResponseEntity<?> crossTenantDelete =
                controller.deletePipeline(bearerRequest(tenantBEditorToken), created.id());
        assertEquals(HttpStatus.FORBIDDEN, crossTenantDelete.getStatusCode());

        ResponseEntity<?> nonAdminDegradedResp =
                controller.setDegradedMode(
                        bearerRequest(tenantAEditorToken), new DegradedModeRequest(true));
        assertEquals(HttpStatus.FORBIDDEN, nonAdminDegradedResp.getStatusCode());
    }

    @Test
    void rejectsCyclesAndUnknownNodeEdgesWith400() {
        CreatePipelineRequest cyclicCreate =
                new CreatePipelineRequest(
                        "Cyclic DAG",
                        List.of(
                                new PipelineNode("n1", "pdf.merge", Map.of(), 0, 0),
                                new PipelineNode("n2", "pdf.split", Map.of(), 100, 0)),
                        List.of(
                                new PipelineEdge("e1", "n1", "n2", ""),
                                new PipelineEdge("e2", "n2", "n1", "")),
                        Map.of());
        ResponseEntity<?> cyclicResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken), "idem-cycle", cyclicCreate);
        assertEquals(HttpStatus.BAD_REQUEST, cyclicResp.getStatusCode());

        CreatePipelineRequest unknownEndpointCreate =
                new CreatePipelineRequest(
                        "Broken Edge DAG",
                        List.of(new PipelineNode("n1", "pdf.merge", Map.of(), 0, 0)),
                        List.of(new PipelineEdge("e1", "n1", "missing-node", "")),
                        Map.of());
        ResponseEntity<?> brokenEdgeResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken),
                        "idem-broken-edge",
                        unknownEndpointCreate);
        assertEquals(HttpStatus.BAD_REQUEST, brokenEdgeResp.getStatusCode());
    }

    @Test
    void rejectsDivergentIdempotencyAndStaleExpectedVersionWith409() {
        CreatePipelineRequest firstReq =
                new CreatePipelineRequest(
                        "Original DAG",
                        List.of(new PipelineNode("n1", "pdf.merge", Map.of(), 0, 0)),
                        List.of(),
                        Map.of());
        ResponseEntity<?> firstResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken), "idem-conflict-1", firstReq);
        assertEquals(HttpStatus.CREATED, firstResp.getStatusCode());
        PipelineRecord created = (PipelineRecord) firstResp.getBody();
        assertNotNull(created);

        CreatePipelineRequest divergentReq =
                new CreatePipelineRequest(
                        "Different DAG",
                        List.of(new PipelineNode("n1", "pdf.compress", Map.of(), 0, 0)),
                        List.of(),
                        Map.of());
        ResponseEntity<?> divergentResp =
                controller.createPipeline(
                        bearerRequest(tenantAEditorToken), "idem-conflict-1", divergentReq);
        assertEquals(HttpStatus.CONFLICT, divergentResp.getStatusCode());

        ApplyDeltaRequest staleDelta =
                new ApplyDeltaRequest(
                        99L,
                        List.of(
                                new PipelineDelta(
                                        "d1",
                                        2L,
                                        "UPSERT_NODE",
                                        new PipelineNode("n2", "pdf.ocr", Map.of(), 100, 100),
                                        null,
                                        "")));
        ResponseEntity<?> staleResp =
                controller.applyDeltas(bearerRequest(tenantAEditorToken), created.id(), staleDelta);
        assertEquals(HttpStatus.CONFLICT, staleResp.getStatusCode());
    }

    @Test
    void isolatesDegradedModeStrictlyPerTenant() {
        ResponseEntity<?> enableDegradedA =
                controller.setDegradedMode(
                        bearerRequest(tenantAAdminToken), new DegradedModeRequest(true));
        assertEquals(HttpStatus.OK, enableDegradedA.getStatusCode());
        DegradedModeResponse degradedStateA = (DegradedModeResponse) enableDegradedA.getBody();
        assertNotNull(degradedStateA);
        assertTrue(degradedStateA.degradedModeEnabled());

        CreatePipelineRequest req =
                new CreatePipelineRequest(
                        "Isolated Pipeline",
                        List.of(new PipelineNode("n1", "pdf.compress", Map.of(), 10, 20)),
                        List.of(),
                        Map.of());

        ResponseEntity<?> tenantACreate =
                controller.createPipeline(bearerRequest(tenantAEditorToken), "idem-deg-a", req);
        assertEquals(HttpStatus.CREATED, tenantACreate.getStatusCode());
        PipelineRecord recordA = (PipelineRecord) tenantACreate.getBody();
        assertNotNull(recordA);
        assertTrue(recordA.degradedFallbackUsed());
        assertTrue(recordA.latencyMs() < 45L);

        ResponseEntity<?> tenantBCreate =
                controller.createPipeline(bearerRequest(tenantBEditorToken), "idem-deg-b", req);
        assertEquals(HttpStatus.CREATED, tenantBCreate.getStatusCode());
        PipelineRecord recordB = (PipelineRecord) tenantBCreate.getBody();
        assertNotNull(recordB);
        assertFalse(recordB.degradedFallbackUsed());
    }

    private static MockHttpServletRequest bearerRequest(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }
}
