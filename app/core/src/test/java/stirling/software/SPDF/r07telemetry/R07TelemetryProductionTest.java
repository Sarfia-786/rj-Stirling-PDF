package stirling.software.SPDF.r07telemetry;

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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.CreateTelemetryWindowRequest;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetrySloWindowRecord;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.TelemetryWindowListResponse;
import stirling.software.SPDF.r07telemetry.R07TelemetryModels.UpdateTelemetryWindowRequest;

import tools.jackson.databind.ObjectMapper;

class R07TelemetryProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R07TelemetryRepository repository;
    private R07TelemetryService service;
    private R07TelemetryController controller;

    @BeforeEach
    void setUp() {
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(secret, new ObjectMapper(), Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R07TelemetryRepository(null);
        service = new R07TelemetryService(repository, Clock.systemUTC(), 30);
        controller = new R07TelemetryController(authGuard, service);
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-f11-test");
        return req;
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeaderRequestsWith401() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Tenant-Id", "tenant-a");
        req.addHeader("X-User-Roles", "ADMIN");
        ResponseEntity<Map<String, Object>> res = controller.listWindows(req);
        assertEquals(401, res.getStatusCode().value());
    }

    @Test
    void enforcesCrossTenantIsolationAndRoleChecksWith403() {
        MockHttpServletRequest viewerReq = authRequest("tenant-a", "user-v", Set.of("VIEWER"));
        CreateTelemetryWindowRequest body =
                new CreateTelemetryWindowRequest(
                        "pdf-merge", 5, 0.01, 200.0, 0.1, 120.0, 0, 100, false);
        assertEquals(
                403, controller.createWindow(viewerReq, "idem-1", body).getStatusCode().value());

        MockHttpServletRequest mismatchReq = authRequest("tenant-a", "user-op", Set.of("OPERATOR"));
        mismatchReq.removeHeader("X-Tenant-Id");
        mismatchReq.addHeader("X-Tenant-Id", "tenant-b");
        assertEquals(403, controller.listWindows(mismatchReq).getStatusCode().value());
    }

    @Test
    void tailSamplingRetains100PercentOfErrorsHighLatencyAndCostAnomalies() {
        MockHttpServletRequest opReq = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));

        // Zero base sample rate, but errorCount > 0 -> MUST retain 100%
        CreateTelemetryWindowRequest errorReq =
                new CreateTelemetryWindowRequest(
                        "ocr-worker", 5, 0.01, 200.0, 0.0, 80.0, 2, 100, false);
        ResponseEntity<Map<String, Object>> errRes =
                controller.createWindow(opReq, "idem-err", errorReq);
        assertEquals(201, errRes.getStatusCode().value());
        TelemetrySloWindowRecord errRec = (TelemetrySloWindowRecord) errRes.getBody().get("data");
        assertTrue(errRec.traceRetained());
        assertEquals("TAIL_ERROR_RETAINED_100PCT", errRec.retentionReason());
        assertEquals(1.0, errRec.effectiveSampleRate());
        assertTrue(errRec.sloBreached());

        // Zero base sample rate, high latency -> MUST retain 100%
        CreateTelemetryWindowRequest slowReq =
                new CreateTelemetryWindowRequest(
                        "ocr-worker", 5, 0.05, 150.0, 0.0, 320.0, 0, 100, false);
        ResponseEntity<Map<String, Object>> slowRes =
                controller.createWindow(opReq, "idem-slow", slowReq);
        TelemetrySloWindowRecord slowRec = (TelemetrySloWindowRecord) slowRes.getBody().get("data");
        assertTrue(slowRec.traceRetained());
        assertEquals("TAIL_HIGH_LATENCY_RETAINED_100PCT", slowRec.retentionReason());

        // Cost anomaly -> MUST retain 100%
        CreateTelemetryWindowRequest costReq =
                new CreateTelemetryWindowRequest(
                        "ai-router", 5, 0.05, 500.0, 0.0, 90.0, 0, 50, true);
        ResponseEntity<Map<String, Object>> costRes =
                controller.createWindow(opReq, "idem-cost", costReq);
        TelemetrySloWindowRecord costRec = (TelemetrySloWindowRecord) costRes.getBody().get("data");
        assertTrue(costRec.traceRetained());
        assertEquals("TAIL_COST_ANOMALY_RETAINED_100PCT", costRec.retentionReason());
    }

    @Test
    void enforcesIdempotencyReplayAnd409OnDivergentPayload() {
        MockHttpServletRequest opReq = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateTelemetryWindowRequest body =
                new CreateTelemetryWindowRequest(
                        "pdf-sign", 10, 0.02, 250.0, 0.25, 100.0, 0, 100, false);
        ResponseEntity<Map<String, Object>> first =
                controller.createWindow(opReq, "idem-dup", body);
        assertEquals(201, first.getStatusCode().value());
        TelemetrySloWindowRecord firstRec = (TelemetrySloWindowRecord) first.getBody().get("data");

        ResponseEntity<Map<String, Object>> replay =
                controller.createWindow(opReq, "idem-dup", body);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(Boolean.TRUE, replay.getBody().get("idempotentReplay"));
        assertEquals(firstRec.id(), ((TelemetrySloWindowRecord) replay.getBody().get("data")).id());

        CreateTelemetryWindowRequest divergent =
                new CreateTelemetryWindowRequest(
                        "pdf-sign", 15, 0.02, 250.0, 0.25, 100.0, 0, 100, false);
        assertEquals(
                409, controller.createWindow(opReq, "idem-dup", divergent).getStatusCode().value());
    }

    @Test
    void enforcesOptimisticLockingVersionConflict409() {
        MockHttpServletRequest opReq = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateTelemetryWindowRequest body =
                new CreateTelemetryWindowRequest(
                        "pdf-split", 5, 0.05, 200.0, 0.5, 90.0, 0, 100, false);
        TelemetrySloWindowRecord created =
                (TelemetrySloWindowRecord)
                        controller.createWindow(opReq, "idem-ver", body).getBody().get("data");

        ResponseEntity<Map<String, Object>> okUpdate =
                controller.updateWindow(
                        opReq,
                        created.id(),
                        new UpdateTelemetryWindowRequest(1L, 110.0, 0, 120, false));
        assertEquals(200, okUpdate.getStatusCode().value());
        assertEquals(2L, ((TelemetrySloWindowRecord) okUpdate.getBody().get("data")).version());

        ResponseEntity<Map<String, Object>> staleUpdate =
                controller.updateWindow(
                        opReq,
                        created.id(),
                        new UpdateTelemetryWindowRequest(1L, 115.0, 0, 130, false));
        assertEquals(409, staleUpdate.getStatusCode().value());
    }

    @Test
    void isolatesCircuitBreakerDegradedModePerTenant() {
        MockHttpServletRequest tenantA = authRequest("tenant-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest tenantB = authRequest("tenant-b", "op-b", Set.of("OPERATOR"));

        for (int i = 0; i < 5; i++) {
            CreateTelemetryWindowRequest breach =
                    new CreateTelemetryWindowRequest(
                            "pdf-ocr", 5, 0.01, 100.0, 0.1, 450.0, 10, 100, false);
            controller.createWindow(tenantA, "idem-cb-" + i, breach);
        }

        TelemetryWindowListResponse listA =
                (TelemetryWindowListResponse) controller.listWindows(tenantA).getBody().get("data");
        TelemetryWindowListResponse listB =
                (TelemetryWindowListResponse) controller.listWindows(tenantB).getBody().get("data");
        assertTrue(listA.tenantDegradedMode());
        assertFalse(listB.tenantDegradedMode());
    }

    @Test
    void cascadingDeletePreventsResurrectionWhileRetainingImmutableUsageLedger() {
        MockHttpServletRequest opReq = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateTelemetryWindowRequest body =
                new CreateTelemetryWindowRequest(
                        "pdf-redact", 5, 0.05, 300.0, 0.5, 100.0, 0, 100, false);
        TelemetrySloWindowRecord created =
                (TelemetrySloWindowRecord)
                        controller.createWindow(opReq, "idem-del", body).getBody().get("data");

        assertEquals(200, controller.deleteWindow(opReq, created.id()).getStatusCode().value());
        assertEquals(404, controller.getWindow(opReq, created.id()).getStatusCode().value());
        assertTrue(repository.listSamples(created.id(), "tenant-a").isEmpty());

        ResponseEntity<Map<String, Object>> usageRes = controller.listUsage(opReq);
        assertEquals(200, usageRes.getStatusCode().value());
        assertTrue(((List<?>) usageRes.getBody().get("items")).size() >= 3);
    }

    @Test
    void enforcesRateLimit429AndReturnsAuthenticatedSseStream() {
        R07TelemetryService tightService =
                new R07TelemetryService(repository, Clock.systemUTC(), 2);
        R07TelemetryController tightController =
                new R07TelemetryController(authGuard, tightService);
        MockHttpServletRequest opReq = authRequest("tenant-rl", "op-rl", Set.of("OPERATOR"));

        assertEquals(200, tightController.listWindows(opReq).getStatusCode().value());
        assertEquals(200, tightController.listWindows(opReq).getStatusCode().value());
        assertEquals(429, tightController.listWindows(opReq).getStatusCode().value());

        MockHttpServletRequest sseReq = authRequest("tenant-sse", "op-sse", Set.of("VIEWER"));
        SseEmitter emitter = controller.streamTelemetryEvents(sseReq);
        assertNotNull(emitter);
    }
}
