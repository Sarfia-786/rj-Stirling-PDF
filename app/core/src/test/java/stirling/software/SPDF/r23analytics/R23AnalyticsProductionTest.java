package stirling.software.SPDF.r23analytics;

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
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.CreateScheduleRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.MintEmbedTokenRequest;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.MintedEmbedToken;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.ReportScheduleRecord;
import stirling.software.SPDF.r23analytics.R23AnalyticsModels.UpdateScheduleRequest;

import tools.jackson.databind.ObjectMapper;

class R23AnalyticsProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R23AnalyticsRepository repository;
    private R23AnalyticsService service;
    private R23AnalyticsController controller;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(secret, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R23AnalyticsRepository(null);
        service = new R23AnalyticsService(repository, mapper, Clock.systemUTC(), 30);
        controller = new R23AnalyticsController(authGuard, service);
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-f23-test");
        return req;
    }

    @Test
    void rejectsUnauthenticated401AndViewerWrite403() {
        MockHttpServletRequest anon = new MockHttpServletRequest();
        assertEquals(401, controller.listSchedules(anon).getStatusCode().value());

        MockHttpServletRequest viewer = authRequest("tenant-a", "v-1", Set.of("VIEWER"));
        CreateScheduleRequest req =
                new CreateScheduleRequest("exec-pdf-kpis", "Executive KPIs", "0 9 * * 1", 6, 15);
        assertEquals(403, controller.createSchedule(viewer, "idem-1", req).getStatusCode().value());
    }

    @Test
    void mintsAndVerifiesRs256EmbedJwtAndEnforcesOptimisticLocking() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateScheduleRequest req =
                new CreateScheduleRequest("exec-pdf-kpis", "Executive KPIs", "0 9 * * 1", 6, 15);
        ReportScheduleRecord created =
                (ReportScheduleRecord)
                        controller.createSchedule(op, "idem-s1", req).getBody().get("data");

        ResponseEntity<Map<String, Object>> mintRes =
                controller.mintEmbedToken(op, created.id(), new MintEmbedTokenRequest("cfo-1", 15));
        assertEquals(200, mintRes.getStatusCode().value());
        MintedEmbedToken minted = (MintedEmbedToken) mintRes.getBody().get("token");
        assertTrue(service.verifyEmbedJwt(minted.jwt(), "tenant-a"));
        assertFalse(service.verifyEmbedJwt(minted.jwt(), "tenant-b"));
        assertFalse(service.verifyEmbedJwt(minted.jwt() + "X", "tenant-a"));

        // Version is now 2 after minting; stale version 1 -> 409
        assertEquals(
                409,
                controller
                        .updateSchedule(
                                op,
                                created.id(),
                                new UpdateScheduleRequest(1L, "0 10 * * 1", "PAUSED"))
                        .getStatusCode()
                        .value());
        ResponseEntity<Map<String, Object>> updatedRes =
                controller.updateSchedule(
                        op, created.id(), new UpdateScheduleRequest(2L, "0 10 * * 1", "PAUSED"));
        assertEquals(200, updatedRes.getStatusCode().value());
        assertEquals("PAUSED", ((ReportScheduleRecord) updatedRes.getBody().get("data")).status());
    }

    @Test
    void enforcesIdempotencyConflict409AndCrossTenantIsolation() {
        MockHttpServletRequest tenantA = authRequest("tenant-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest tenantB = authRequest("tenant-b", "op-b", Set.of("OPERATOR"));
        CreateScheduleRequest req =
                new CreateScheduleRequest("ops-daily", "Ops Daily", "0 8 * * *", 4, 30);
        ReportScheduleRecord created =
                (ReportScheduleRecord)
                        controller.createSchedule(tenantA, "idem-d", req).getBody().get("data");

        assertEquals(
                200, controller.createSchedule(tenantA, "idem-d", req).getStatusCode().value());
        CreateScheduleRequest divergent =
                new CreateScheduleRequest("ops-weekly", "Ops Weekly", "0 8 * * 1", 4, 30);
        assertEquals(
                409,
                controller.createSchedule(tenantA, "idem-d", divergent).getStatusCode().value());
        assertEquals(404, controller.getSchedule(tenantB, created.id()).getStatusCode().value());
    }

    @Test
    void cascadingDeleteRateLimit429AndSseStream() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        CreateScheduleRequest req =
                new CreateScheduleRequest("del-dash", "Temp Dash", "0 7 * * *", 2, 10);
        ReportScheduleRecord created =
                (ReportScheduleRecord)
                        controller.createSchedule(op, "idem-del", req).getBody().get("data");
        assertEquals(200, controller.deleteSchedule(op, created.id()).getStatusCode().value());
        assertEquals(404, controller.getSchedule(op, created.id()).getStatusCode().value());
        assertTrue(((List<?>) controller.listUsage(op).getBody().get("items")).size() >= 3);

        R23AnalyticsService tight =
                new R23AnalyticsService(repository, new ObjectMapper(), Clock.systemUTC(), 2);
        R23AnalyticsController tightCtrl = new R23AnalyticsController(authGuard, tight);
        MockHttpServletRequest rl = authRequest("tenant-rl", "op-rl", Set.of("OPERATOR"));
        assertEquals(200, tightCtrl.listSchedules(rl).getStatusCode().value());
        assertEquals(200, tightCtrl.listSchedules(rl).getStatusCode().value());
        assertEquals(429, tightCtrl.listSchedules(rl).getStatusCode().value());

        SseEmitter emitter =
                controller.streamScheduleEvents(authRequest("tenant-s", "v-1", Set.of("VIEWER")));
        assertNotNull(emitter);
    }
}
