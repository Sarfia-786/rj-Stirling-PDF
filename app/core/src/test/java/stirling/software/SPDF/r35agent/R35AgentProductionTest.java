package stirling.software.SPDF.r35agent;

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
import stirling.software.SPDF.r35agent.R35AgentModels.CreateAgentRequest;
import stirling.software.SPDF.r35agent.R35AgentModels.DomainAgentRecord;
import stirling.software.SPDF.r35agent.R35AgentModels.UpdateAgentRequest;
import stirling.software.SPDF.r35agent.R35AgentModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R35AgentProductionTest {

    private R35AgentController controller;
    private String adminToken;
    private String viewerToken;

    @BeforeEach
    void setUp() {
        PlatformTokenCodec codec =
                new PlatformTokenCodec("test-r35-agent-secret-key-32bytes!", new ObjectMapper());
        controller =
                new R35AgentController(
                        new PlatformAuthGuard(codec),
                        new R35AgentService(new R35AgentRepository(), 30));
        adminToken =
                codec.issueBearerToken(
                        "tenant-a", "user-admin", Set.of("ADMIN"), Duration.ofMinutes(15));
        viewerToken =
                codec.issueBearerToken(
                        "tenant-a", "user-viewer", Set.of("VIEWER"), Duration.ofMinutes(15));
    }

    private MockHttpServletRequest req(String token, String tenant) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        if (token != null) r.addHeader("Authorization", "Bearer " + token);
        if (tenant != null) r.addHeader("X-Tenant-Id", tenant);
        return r;
    }

    @Test
    void rejectsUnauth401AndViewerWrite403() {
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.list(new MockHttpServletRequest()).getStatusCode());
        CreateAgentRequest body = new CreateAgentRequest("opt-1", "cut latency", 5, 100.0, 200.0);
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller.create(req(viewerToken, "tenant-a"), "k1", body).getStatusCode());
    }

    @Test
    void rejectsOutOfBoundsIterationsWith400() {
        CreateAgentRequest bad = new CreateAgentRequest("opt-bad", "loop", 50, 100.0, 200.0);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller.create(req(adminToken, "tenant-a"), "k2", bad).getStatusCode());
    }

    @Test
    void detectsLatencyImprovementAndRegressionAndTracksUsage() {
        CreateAgentRequest body = new CreateAgentRequest("opt-v2", "reduce p95", 5, 100.0, 200.0);
        ResponseEntity<?> created = controller.create(req(adminToken, "tenant-a"), "k-ok", body);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        DomainAgentRecord rec = (DomainAgentRecord) created.getBody();
        assertNotNull(rec);

        ResponseEntity<?> regressed =
                controller.update(
                        req(adminToken, "tenant-a"),
                        rec.id(),
                        new UpdateAgentRequest(1L, "OPTIMIZING", 250.0));
        assertEquals(HttpStatus.OK, regressed.getStatusCode());
        DomainAgentRecord after = (DomainAgentRecord) regressed.getBody();
        assertTrue(after.degradedMode());
        assertEquals("DEGRADED", after.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .update(
                                req(adminToken, "tenant-a"),
                                rec.id(),
                                new UpdateAgentRequest(1L, "ACTIVE", 90.0))
                        .getStatusCode());
        assertEquals(
                HttpStatus.NO_CONTENT,
                controller.delete(req(adminToken, "tenant-a"), rec.id()).getStatusCode());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usage =
                (List<UsageLedgerRecord>) controller.usage(req(adminToken, "tenant-a")).getBody();
        assertEquals(3, usage.size());
        assertTrue(controller.stream(req(adminToken, "tenant-a")).getBody() instanceof SseEmitter);
    }
}
