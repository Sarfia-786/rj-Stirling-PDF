package stirling.software.SPDF.zeroknowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.RamProcessRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.UpdateSessionStateRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeRecord;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeTenantUsage;

import tools.jackson.databind.ObjectMapper;

class ZeroKnowledgeProductionTest {

    private static final String SAMPLE_PDF_B64 =
            Base64.getEncoder()
                    .encodeToString(
                            "%PDF-1.7\n1 0 obj<<>>endobj\n%%EOF"
                                    .getBytes(StandardCharsets.US_ASCII));

    private PlatformTokenCodec tokenCodec;
    private ZeroKnowledgeService service;
    private ZeroKnowledgeController controller;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec("r43-f07-prod-test-secret-key-32-bytes", mapper);
        PlatformAuthGuard guard = new PlatformAuthGuard(tokenCodec);
        ZeroKnowledgeRepository repo = new ZeroKnowledgeRepository(null);
        service = new ZeroKnowledgeService(repo, mapper);
        controller = new ZeroKnowledgeController(service, guard, mapper);
    }

    private MockHttpServletRequest authReq(String tenant, String user, Set<String> roles) {
        String token = tokenCodec.issueBearerToken(tenant, user, roles, Duration.ofMinutes(15));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    @Test
    void ramEncryptionZeroizationCircuitBreakerSseAndOptimisticLifecycle() {
        MockHttpServletRequest opReq = authReq("tenant-zk-a", "alice", Set.of("OPERATOR"));
        RamProcessRequest procReq =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/zk", false, 0);

        ResponseEntity<Map<String, Object>> created =
                controller.processInRam(opReq, "idem-f07-001", procReq);
        assertEquals(201, created.getStatusCode().value());
        ZeroKnowledgeRecord rec = (ZeroKnowledgeRecord) created.getBody().get("session");
        assertNotNull(rec);
        assertEquals("ZEROIZED", rec.state());
        assertEquals("AES/GCM/NoPadding", rec.cipherAlgorithm());
        assertNotEquals(rec.plaintextSha256(), rec.ciphertextSha256());
        assertTrue(rec.zeroizedBytes() > 32L);
        assertEquals("CLOSED", rec.circuitState());
        assertEquals("CLOUDEVENT_DISPATCHED", rec.webhookStatus());
        assertTrue(rec.backoffMs() >= 250L);

        // Idempotent replay + divergent conflict 409
        ResponseEntity<Map<String, Object>> replay =
                controller.processInRam(opReq, "idem-f07-001", procReq);
        assertEquals(rec.id(), ((ZeroKnowledgeRecord) replay.getBody().get("session")).id());

        RamProcessRequest divergent =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/other", false, 0);
        assertEquals(
                409,
                controller.processInRam(opReq, "idem-f07-001", divergent).getStatusCode().value());

        // Per-target circuit breaker trips after 3 consecutive failures without affecting other
        // targets
        String flakyTarget = "https://flaky.example.com/hook";
        for (int i = 1; i <= 3; i++) {
            ResponseEntity<Map<String, Object>> r =
                    controller.processInRam(
                            opReq,
                            "idem-flaky-" + i,
                            new RamProcessRequest(SAMPLE_PDF_B64, flakyTarget, true, i));
            ZeroKnowledgeRecord zr = (ZeroKnowledgeRecord) r.getBody().get("session");
            if (i < 3) {
                assertEquals("CLOSED", zr.circuitState());
            } else {
                assertEquals("OPEN", zr.circuitState());
                assertEquals("CIRCUIT_TRIPPED_RETRY_SCHEDULED", zr.webhookStatus());
            }
        }
        // Separate healthy target remains CLOSED
        ZeroKnowledgeRecord healthy =
                (ZeroKnowledgeRecord)
                        controller
                                .processInRam(
                                        opReq,
                                        "idem-healthy",
                                        new RamProcessRequest(
                                                SAMPLE_PDF_B64,
                                                "https://healthy.example.com/hook",
                                                false,
                                                0))
                                .getBody()
                                .get("session");
        assertEquals("CLOSED", healthy.circuitState());

        // SSE stream carries eventType and auditChecksum
        ResponseEntity<byte[]> sse = controller.streamEvents(opReq, rec.id());
        assertEquals(200, sse.getStatusCode().value());
        String sseBody = new String(sse.getBody(), StandardCharsets.UTF_8);
        assertTrue(sseBody.contains(ZeroKnowledgeService.EVENT_TYPE));
        assertTrue(sseBody.contains(rec.auditChecksum()));

        // Optimistic lock update + stale version 409
        ResponseEntity<Map<String, Object>> updated =
                controller.updateState(
                        opReq,
                        rec.id(),
                        new UpdateSessionStateRequest(1L, "DELIVERED", "Confirmed"));
        assertEquals(200, updated.getStatusCode().value());
        assertEquals(2L, ((ZeroKnowledgeRecord) updated.getBody().get("session")).version());
        assertEquals(
                409,
                controller
                        .updateState(
                                opReq,
                                rec.id(),
                                new UpdateSessionStateRequest(1L, "ARCHIVED", "Stale"))
                        .getStatusCode()
                        .value());

        // Admin cascade delete without resurrection
        MockHttpServletRequest adminReq = authReq("tenant-zk-a", "root", Set.of("ADMIN"));
        assertEquals(200, controller.deleteSession(adminReq, rec.id()).getStatusCode().value());
        assertEquals(404, controller.getSession(opReq, rec.id()).getStatusCode().value());
    }

    @Test
    void failClosedAuthTenantIsolationDegradedModeAndInputValidation() {
        // Spoofed headers without verified credential -> 401
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-User-Id", "attacker");
        spoofed.addHeader("X-Roles", "ADMIN");
        assertEquals(401, controller.listSessions(spoofed).getStatusCode().value());

        // Viewer forbidden from write/admin -> 403
        MockHttpServletRequest viewer = authReq("tenant-zk-a", "bob", Set.of("VIEWER"));
        RamProcessRequest req =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/zk", false, 0);
        assertEquals(403, controller.processInRam(viewer, "idem-v1", req).getStatusCode().value());
        assertEquals(403, controller.setDegradedMode(viewer, true).getStatusCode().value());

        // Per-tenant degraded mode isolation
        MockHttpServletRequest adminA = authReq("tenant-zk-a", "admin-a", Set.of("ADMIN"));
        MockHttpServletRequest opA = authReq("tenant-zk-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest opB = authReq("tenant-zk-b", "op-b", Set.of("OPERATOR"));
        assertEquals(200, controller.setDegradedMode(adminA, true).getStatusCode().value());

        ZeroKnowledgeRecord recA =
                (ZeroKnowledgeRecord)
                        controller.processInRam(opA, "idem-deg", req).getBody().get("session");
        ZeroKnowledgeRecord recB =
                (ZeroKnowledgeRecord)
                        controller.processInRam(opB, "idem-deg", req).getBody().get("session");
        assertTrue(recA.degradedFallbackUsed());
        assertEquals("ZEROIZED_DEGRADED", recA.state());
        assertFalse(recB.degradedFallbackUsed());
        assertEquals("ZEROIZED", recB.state());

        // Cross-tenant isolation (404) & header mismatch (403)
        assertEquals(404, controller.getSession(opB, recA.id()).getStatusCode().value());
        MockHttpServletRequest mismatch = authReq("tenant-zk-a", "op-a", Set.of("OPERATOR"));
        mismatch.addHeader("X-Tenant-Id", "tenant-zk-b");
        assertEquals(403, controller.getSession(mismatch, recA.id()).getStatusCode().value());

        // Invalid URL & invalid PDF -> 400
        assertEquals(
                400,
                controller
                        .processInRam(
                                opA,
                                "idem-bad-url",
                                new RamProcessRequest(SAMPLE_PDF_B64, "ftp://bad", false, 0))
                        .getStatusCode()
                        .value());
        assertEquals(
                400,
                controller
                        .processInRam(
                                opA,
                                "idem-bad-pdf",
                                new RamProcessRequest(
                                        Base64.getEncoder()
                                                .encodeToString(
                                                        "TEXT".getBytes(StandardCharsets.UTF_8)),
                                        "https://ok.example.com",
                                        false,
                                        0))
                        .getStatusCode()
                        .value());

        ZeroKnowledgeTenantUsage usage =
                (ZeroKnowledgeTenantUsage) controller.getUsage(opA).getBody().get("usage");
        assertNotNull(usage);
        assertEquals(1L, usage.totalSessionsProcessed());
        assertTrue(usage.degradedModeActive());
    }
}
