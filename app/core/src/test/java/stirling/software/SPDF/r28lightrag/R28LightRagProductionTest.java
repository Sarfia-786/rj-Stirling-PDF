package stirling.software.SPDF.r28lightrag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.CreateLightRagRequest;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.GraphEdge;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.LightRagContextRecord;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.UpdateLightRagRequest;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R28LightRagProductionTest {

    private R28LightRagController controller;
    private String adminToken;
    private String viewerToken;

    @BeforeEach
    void setUp() {
        PlatformTokenCodec codec =
                new PlatformTokenCodec("test-r28-lightrag-secret-key-32bytes!", new ObjectMapper());
        PlatformAuthGuard guard = new PlatformAuthGuard(codec);
        R28LightRagService service = new R28LightRagService(new R28LightRagRepository(), 30);
        controller = new R28LightRagController(guard, service);
        adminToken =
                codec.issueBearerToken(
                        "tenant-a", "user-admin", Set.of("ADMIN"), Duration.ofMinutes(15));
        viewerToken =
                codec.issueBearerToken(
                        "tenant-a", "user-viewer", Set.of("VIEWER"), Duration.ofMinutes(15));
    }

    private MockHttpServletRequest authedReq(String token, String tenantHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        if (token != null) {
            req.addHeader("Authorization", "Bearer " + token);
        }
        if (tenantHeader != null) {
            req.addHeader("X-Tenant-Id", tenantHeader);
        }
        return req;
    }

    @Test
    void rejectsUnauthWith401AndViewerWriteWith403() {
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.list(new MockHttpServletRequest()).getStatusCode());
        CreateLightRagRequest req =
                new CreateLightRagRequest(
                        "g1", "A", 2, "find path", List.of(new GraphEdge("A", "B")));
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .create(authedReq(viewerToken, "tenant-a"), "idem-v", req)
                        .getStatusCode());
    }

    @Test
    void rejectsCyclicDagWith400() {
        List<GraphEdge> cycle =
                List.of(new GraphEdge("A", "B"), new GraphEdge("B", "C"), new GraphEdge("C", "A"));
        CreateLightRagRequest req = new CreateLightRagRequest("g-cyc", "A", 3, "q", cycle);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .create(authedReq(adminToken, "tenant-a"), "idem-cyc", req)
                        .getStatusCode());
    }

    @Test
    void traversesBoundedMultiHopSubgraphAndIdempotencyReplay() {
        List<GraphEdge> edges =
                List.of(new GraphEdge("A", "B"), new GraphEdge("B", "C"), new GraphEdge("C", "D"));
        CreateLightRagRequest req =
                new CreateLightRagRequest("g-ok", "A", 2, "find related", edges);
        ResponseEntity<?> created =
                controller.create(authedReq(adminToken, "tenant-a"), "idem-1", req);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        LightRagContextRecord rec = (LightRagContextRecord) created.getBody();
        assertNotNull(rec);
        assertEquals(List.of("A", "B", "C"), rec.reachableNodes());
        assertEquals(64, rec.subgraphSha256().length());

        ResponseEntity<?> replay =
                controller.create(authedReq(adminToken, "tenant-a"), "idem-1", req);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
    }

    @Test
    void optimisticLockingUpdateDeleteUsageAndSseStream() {
        List<GraphEdge> edges =
                List.of(new GraphEdge("A", "B"), new GraphEdge("B", "C"), new GraphEdge("C", "D"));
        CreateLightRagRequest req = new CreateLightRagRequest("g-upd", "A", 1, "q", edges);
        LightRagContextRecord rec =
                (LightRagContextRecord)
                        controller
                                .create(authedReq(adminToken, "tenant-a"), "idem-u", req)
                                .getBody();
        assertNotNull(rec);
        assertEquals(List.of("A", "B"), rec.reachableNodes());

        ResponseEntity<?> updatedRes =
                controller.update(
                        authedReq(adminToken, "tenant-a"),
                        rec.id(),
                        new UpdateLightRagRequest(1L, 3, "ACTIVE"));
        assertEquals(HttpStatus.OK, updatedRes.getStatusCode());
        assertEquals(
                List.of("A", "B", "C", "D"),
                ((LightRagContextRecord) updatedRes.getBody()).reachableNodes());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .update(
                                authedReq(adminToken, "tenant-a"),
                                rec.id(),
                                new UpdateLightRagRequest(1L, 2, "ARCHIVED"))
                        .getStatusCode());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller.delete(authedReq(adminToken, "tenant-a"), rec.id()).getStatusCode());

        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usage =
                (List<UsageLedgerRecord>)
                        controller.usage(authedReq(adminToken, "tenant-a")).getBody();
        assertEquals(3, usage.size());

        ResponseEntity<?> streamRes = controller.stream(authedReq(adminToken, "tenant-a"));
        assertTrue(streamRes.getBody() instanceof SseEmitter);
    }
}
