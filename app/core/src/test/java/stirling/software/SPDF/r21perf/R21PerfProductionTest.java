package stirling.software.SPDF.r21perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r21perf.R21PerfModels.CreateBenchmarkRequest;
import stirling.software.SPDF.r21perf.R21PerfModels.PerfBenchmarkRecord;
import stirling.software.SPDF.r21perf.R21PerfModels.UpdateBenchmarkRequest;

import tools.jackson.databind.ObjectMapper;

class R21PerfProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R21PerfRepository repository;
    private R21PerfService service;
    private R21PerfController controller;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(secret, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R21PerfRepository(null);
        service = new R21PerfService(repository, Clock.systemUTC(), 30);
        controller = new R21PerfController(authGuard, service);
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-f21-test");
        return req;
    }

    @Test
    void rejectsUnauthenticated401AndViewerWrite403() {
        MockHttpServletRequest anon = new MockHttpServletRequest();
        assertEquals(401, controller.listBenchmarks(anon).getStatusCode().value());

        MockHttpServletRequest viewer = authRequest("tenant-a", "v-1", Set.of("VIEWER"));
        CreateBenchmarkRequest req =
                new CreateBenchmarkRequest(
                        "rearrange-v1", "/api/v1/general/rearrange-pages", 300, 200, 90);
        assertEquals(
                403, controller.createBenchmark(viewer, "idem-1", req).getStatusCode().value());
    }

    @Test
    void evaluatesP95ReductionSlaAndDegradedModeWithEtagAndSingleflight() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateBenchmarkRequest fast =
                new CreateBenchmarkRequest("rearrange-fast", "/api/v1/rearrange", 300, 200, 100);
        ResponseEntity<Map<String, Object>> fastRes =
                controller.createBenchmark(op, "idem-f", fast);
        assertEquals(201, fastRes.getStatusCode().value());
        assertNotNull(fastRes.getHeaders().getETag());
        PerfBenchmarkRecord fastRec = (PerfBenchmarkRecord) fastRes.getBody().get("data");
        assertEquals("OPTIMIZED", fastRec.status());
        assertEquals(50.0, fastRec.reductionPct());
        assertFalse(fastRec.degradedMode());

        // Update with slower P95 -> DEGRADED, optimistic locking 409 on stale version
        assertEquals(
                409,
                controller
                        .updateBenchmark(
                                op, fastRec.id(), new UpdateBenchmarkRequest(99L, 180, 300))
                        .getStatusCode()
                        .value());
        ResponseEntity<Map<String, Object>> degRes =
                controller.updateBenchmark(
                        op, fastRec.id(), new UpdateBenchmarkRequest(1L, 180, 300));
        assertEquals(200, degRes.getStatusCode().value());
        PerfBenchmarkRecord degRec = (PerfBenchmarkRecord) degRes.getBody().get("data");
        assertEquals("DEGRADED", degRec.status());
        assertTrue(degRec.degradedMode());

        // Singleflight coalescing executes loader once
        AtomicInteger calls = new AtomicInteger();
        String out =
                service.coalesce(
                        "tenant-a",
                        "key-1",
                        () -> {
                            calls.incrementAndGet();
                            return "cached-val";
                        });
        assertEquals("cached-val", out);
        assertEquals(1, calls.get());
    }

    @Test
    void enforcesIdempotencyConflict409AndCrossTenantIsolation() {
        MockHttpServletRequest tenantA = authRequest("tenant-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest tenantB = authRequest("tenant-b", "op-b", Set.of("OPERATOR"));
        CreateBenchmarkRequest req =
                new CreateBenchmarkRequest("k-dup", "/api/v1/merge", 120, 300, 120);
        PerfBenchmarkRecord created =
                (PerfBenchmarkRecord)
                        controller.createBenchmark(tenantA, "idem-d", req).getBody().get("data");

        assertEquals(
                200, controller.createBenchmark(tenantA, "idem-d", req).getStatusCode().value());
        CreateBenchmarkRequest divergent =
                new CreateBenchmarkRequest("k-dup-2", "/api/v1/merge", 120, 300, 120);
        assertEquals(
                409,
                controller.createBenchmark(tenantA, "idem-d", divergent).getStatusCode().value());
        assertEquals(404, controller.getBenchmark(tenantB, created.id()).getStatusCode().value());
    }

    @Test
    void cascadingDeleteRateLimit429AndSseStream() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateBenchmarkRequest req =
                new CreateBenchmarkRequest("k-del", "/api/v1/split", 60, 100, 50);
        PerfBenchmarkRecord created =
                (PerfBenchmarkRecord)
                        controller.createBenchmark(op, "idem-del", req).getBody().get("data");
        assertEquals(200, controller.deleteBenchmark(op, created.id()).getStatusCode().value());
        assertEquals(404, controller.getBenchmark(op, created.id()).getStatusCode().value());
        assertTrue(repository.listSamples(created.id(), "tenant-a").isEmpty());
        assertTrue(((List<?>) controller.listUsage(op).getBody().get("items")).size() >= 3);

        R21PerfService tight = new R21PerfService(repository, Clock.systemUTC(), 2);
        R21PerfController tightCtrl = new R21PerfController(authGuard, tight);
        MockHttpServletRequest rl = authRequest("tenant-rl", "op-rl", Set.of("OPERATOR"));
        assertEquals(200, tightCtrl.listBenchmarks(rl).getStatusCode().value());
        assertEquals(200, tightCtrl.listBenchmarks(rl).getStatusCode().value());
        assertEquals(429, tightCtrl.listBenchmarks(rl).getStatusCode().value());

        SseEmitter emitter =
                controller.streamPerfEvents(authRequest("tenant-s", "v-1", Set.of("VIEWER")));
        assertNotNull(emitter);
    }
}
