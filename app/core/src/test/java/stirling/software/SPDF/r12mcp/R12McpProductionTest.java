package stirling.software.SPDF.r12mcp;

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
import stirling.software.SPDF.r12mcp.R12McpModels.ApprovalDecisionRequest;
import stirling.software.SPDF.r12mcp.R12McpModels.InvokeToolRequest;
import stirling.software.SPDF.r12mcp.R12McpModels.McpToolInvocationRecord;
import stirling.software.SPDF.r12mcp.R12McpModels.ToolChainStep;

import tools.jackson.databind.ObjectMapper;

class R12McpProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R12McpRepository repository;
    private R12McpService service;
    private R12McpController controller;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(secret, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R12McpRepository(null, mapper);
        service = new R12McpService(repository, mapper, Clock.systemUTC(), secret, 30);
        controller = new R12McpController(authGuard, service);
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-f12-test");
        return req;
    }

    @Test
    void rejectsMissingAuthWith401AndRoleOrTenantMismatchWith403() {
        MockHttpServletRequest anon = new MockHttpServletRequest();
        anon.addHeader("X-Tenant-Id", "tenant-a");
        assertEquals(401, controller.listInvocations(anon).getStatusCode().value());

        MockHttpServletRequest viewer = authRequest("tenant-a", "v-1", Set.of("VIEWER"));
        InvokeToolRequest body =
                new InvokeToolRequest(
                        "pdf.merge",
                        "1.0",
                        Map.of("sourceIds", "a,b", "outputName", "merged.pdf"),
                        false,
                        List.of());
        assertEquals(403, controller.invokeTool(viewer, "idem-1", body).getStatusCode().value());
    }

    @Test
    void validatesStrictJsonSchemaAndVerifiesHmacCapabilityToken() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));

        // Missing required parameter -> 400
        InvokeToolRequest invalid =
                new InvokeToolRequest(
                        "pdf.merge", "1.0", Map.of("sourceIds", "a,b"), false, List.of());
        assertEquals(400, controller.invokeTool(op, "idem-bad", invalid).getStatusCode().value());

        // Valid invocation -> 201 + verifiable HMAC-SHA256 capability token
        InvokeToolRequest valid =
                new InvokeToolRequest(
                        "pdf.merge",
                        "1.0",
                        Map.of("sourceIds", "a,b", "outputName", "out.pdf"),
                        false,
                        List.of(
                                new ToolChainStep("step1", "pdf.ocr", List.of()),
                                new ToolChainStep("step2", "pdf.merge", List.of("step1"))));
        ResponseEntity<Map<String, Object>> res = controller.invokeTool(op, "idem-ok", valid);
        assertEquals(201, res.getStatusCode().value());
        McpToolInvocationRecord rec = (McpToolInvocationRecord) res.getBody().get("data");
        assertEquals("EXECUTED", rec.approvalStatus());
        assertEquals(List.of("step1", "step2"), rec.executionOrder());
        assertTrue(service.verifyCapabilityHmac(rec, rec.capabilityTokenHmac()));
        assertFalse(service.verifyCapabilityHmac(rec, "0000deadbeef"));
    }

    @Test
    void rejectsCyclicToolChainDagWith400() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        InvokeToolRequest cyclic =
                new InvokeToolRequest(
                        "pdf.merge",
                        "1.0",
                        Map.of("sourceIds", "a,b", "outputName", "out.pdf"),
                        false,
                        List.of(
                                new ToolChainStep("s1", "pdf.ocr", List.of("s2")),
                                new ToolChainStep("s2", "pdf.merge", List.of("s1"))));
        assertEquals(400, controller.invokeTool(op, "idem-cyc", cyclic).getStatusCode().value());
    }

    @Test
    void enforcesHumanInTheLoopApprovalStateMachineAndOptimisticLocking() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        MockHttpServletRequest admin = authRequest("tenant-a", "admin-1", Set.of("ADMIN"));

        // High-risk pdf.redact forces PENDING_APPROVAL
        InvokeToolRequest redact =
                new InvokeToolRequest(
                        "pdf.redact",
                        "1.0",
                        Map.of("documentId", "doc-99", "redactionRules", "SSN,EMAIL"),
                        false,
                        List.of());
        McpToolInvocationRecord created =
                (McpToolInvocationRecord)
                        controller.invokeTool(op, "idem-red", redact).getBody().get("data");
        assertEquals("PENDING_APPROVAL", created.approvalStatus());

        // Non-admin operator cannot approve -> 403
        assertEquals(
                403,
                controller
                        .applyDecision(
                                op, created.id(), new ApprovalDecisionRequest(1L, "APPROVE", "ok"))
                        .getStatusCode()
                        .value());

        // Admin approves with expectedVersion=1 -> EXECUTED (v2)
        ResponseEntity<Map<String, Object>> approved =
                controller.applyDecision(
                        admin,
                        created.id(),
                        new ApprovalDecisionRequest(1L, "APPROVE", "Verified"));
        assertEquals(200, approved.getStatusCode().value());
        McpToolInvocationRecord approvedRec =
                (McpToolInvocationRecord) approved.getBody().get("data");
        assertEquals("EXECUTED", approvedRec.approvalStatus());
        assertEquals(2L, approvedRec.version());

        // Re-approving an already executed invocation -> 409
        assertEquals(
                409,
                controller
                        .applyDecision(
                                admin,
                                created.id(),
                                new ApprovalDecisionRequest(2L, "REJECT", "Too late"))
                        .getStatusCode()
                        .value());
    }

    @Test
    void enforcesIdempotencyConflict409AndCascadingDeleteWithImmutableUsage() {
        MockHttpServletRequest op = authRequest("tenant-a", "op-1", Set.of("OPERATOR"));
        InvokeToolRequest req1 =
                new InvokeToolRequest(
                        "pdf.ocr",
                        "1.0",
                        Map.of("documentId", "doc-1", "language", "en"),
                        false,
                        List.of());
        McpToolInvocationRecord first =
                (McpToolInvocationRecord)
                        controller.invokeTool(op, "idem-ocr", req1).getBody().get("data");
        ResponseEntity<Map<String, Object>> replay = controller.invokeTool(op, "idem-ocr", req1);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(first.id(), ((McpToolInvocationRecord) replay.getBody().get("data")).id());

        InvokeToolRequest divergent =
                new InvokeToolRequest(
                        "pdf.ocr",
                        "1.0",
                        Map.of("documentId", "doc-2", "language", "en"),
                        false,
                        List.of());
        assertEquals(409, controller.invokeTool(op, "idem-ocr", divergent).getStatusCode().value());

        assertEquals(200, controller.deleteInvocation(op, first.id()).getStatusCode().value());
        assertEquals(404, controller.getInvocation(op, first.id()).getStatusCode().value());
        assertTrue(repository.listAudit(first.id(), "tenant-a").isEmpty());
        assertTrue(((List<?>) controller.listUsage(op).getBody().get("items")).size() >= 3);
    }

    @Test
    void enforcesRateLimit429AndReturnsAuthenticatedSseStream() {
        ObjectMapper mapper = new ObjectMapper();
        byte[] secret = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        R12McpService tightService =
                new R12McpService(repository, mapper, Clock.systemUTC(), secret, 2);
        R12McpController tightController = new R12McpController(authGuard, tightService);
        MockHttpServletRequest op = authRequest("tenant-rl", "op-rl", Set.of("OPERATOR"));

        assertEquals(200, tightController.listInvocations(op).getStatusCode().value());
        assertEquals(200, tightController.listInvocations(op).getStatusCode().value());
        assertEquals(429, tightController.listInvocations(op).getStatusCode().value());

        MockHttpServletRequest sseReq = authRequest("tenant-sse", "v-1", Set.of("VIEWER"));
        SseEmitter emitter = controller.streamMcpEvents(sseReq);
        assertNotNull(emitter);
    }
}
