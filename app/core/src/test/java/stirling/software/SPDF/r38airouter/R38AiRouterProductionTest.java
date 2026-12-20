package stirling.software.SPDF.r38airouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRouterTenantUsage;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingAuditTransition;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingTraceRecord;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.DegradedModeRequest;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.ModelCandidate;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.RoutePromptRequest;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.UpdateTraceStateRequest;

import tools.jackson.databind.ObjectMapper;

class R38AiRouterProductionTest {

    private static final byte[] TEST_AUTH_SECRET =
            "r38-test-platform-auth-hmac-secret-32b!".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TEST_RECEIPT_SECRET =
            "r38-test-routing-receipt-hmac-secret!!".getBytes(StandardCharsets.UTF_8);

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R38AiRouterRepository repository;
    private R38AiRouterService service;
    private R38AiRouterController controller;

    private String tenantAOperatorToken;
    private String tenantAAdminToken;
    private String tenantAViewerToken;
    private String tenantBOperatorToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_AUTH_SECRET, objectMapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R38AiRouterRepository((javax.sql.DataSource) null, objectMapper);
        service = new R38AiRouterService(repository, TEST_RECEIPT_SECRET);
        controller = new R38AiRouterController(service, authGuard);

        tenantAOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        tenantAAdminToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-view-a", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user-op-b", Set.of("OPERATOR"), Duration.ofHours(1));
    }

    @Test
    void paretoModelSelectionFiltersDominatedCandidatesAndMeetsConstraints() {
        List<ModelCandidate> candidates =
                List.of(
                        new ModelCandidate("dominated-slow", "vendor-x", 0.0020, 900, 0.85, false),
                        new ModelCandidate("pareto-fast", "vendor-y", 0.0005, 300, 0.90, false),
                        new ModelCandidate("pareto-quality", "vendor-z", 0.0012, 650, 0.96, false),
                        new ModelCandidate("too-expensive", "vendor-w", 0.0500, 200, 0.99, false));

        RoutePromptRequest req =
                new RoutePromptRequest(
                        "Summarize quarterly PDF compliance findings.",
                        "idem-pareto-1",
                        "BLOCK",
                        0.0020,
                        700,
                        0.88,
                        1000,
                        candidates);

        ResponseEntity<?> res = controller.createRoute(req, authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.CREATED, res.getStatusCode());

        Map<?, ?> body = assertInstanceOf(Map.class, res.getBody());
        assertEquals(R38AiRouterService.CONTRACT_ID, body.get("contract"));
        assertEquals(R38AiRouterService.EVENT_TYPE, body.get("eventType"));
        assertEquals(Boolean.FALSE, body.get("idempotentReplay"));

        AiRoutingTraceRecord trace =
                assertInstanceOf(AiRoutingTraceRecord.class, body.get("trace"));
        assertFalse("dominated-slow".equals(trace.selectedModel()));
        assertFalse("too-expensive".equals(trace.selectedModel()));
        assertTrue(trace.estimatedCostUsd() <= 0.0020);
        assertTrue(trace.estimatedLatencyMs() <= 700);
        assertTrue(trace.qualityScore() >= 0.88);
        assertFalse(trace.dlpBlocked());
        assertFalse(trace.degradedFallbackUsed());
        assertTrue(trace.latencyMs() >= 0L);
        assertTrue(service.verifyRoutingReceipt(trace));
    }

    @Test
    void dlpRedactModeScrubsSecretsAndPiiBeforeRouting() {
        String sensitivePrompt =
                "Deploy with AKIAIOSFODNN7EXAMPLE for ssn 123-45-6789 and notify alice@example.com";
        RoutePromptRequest req =
                new RoutePromptRequest(
                        sensitivePrompt, "idem-redact-1", "REDACT", 0.01, 1000, 0.75, 500, null);

        ResponseEntity<?> res = controller.createRoute(req, authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.CREATED, res.getStatusCode());

        Map<?, ?> body = assertInstanceOf(Map.class, res.getBody());
        AiRoutingTraceRecord trace =
                assertInstanceOf(AiRoutingTraceRecord.class, body.get("trace"));

        assertFalse(trace.dlpBlocked());
        assertEquals(3, trace.dlpFindingsCount());
        assertFalse(trace.sanitizedPrompt().contains("AKIAIOSFODNN7EXAMPLE"));
        assertFalse(trace.sanitizedPrompt().contains("123-45-6789"));
        assertFalse(trace.sanitizedPrompt().contains("alice@example.com"));
        assertTrue(trace.sanitizedPrompt().contains("[REDACTED:AWS_ACCESS_KEY]"));
        assertTrue(trace.sanitizedPrompt().contains("[REDACTED:SSN]"));
        assertTrue(trace.sanitizedPrompt().contains("[REDACTED:EMAIL]"));
        assertTrue(service.verifyRoutingReceipt(trace));
    }

    @Test
    void dlpBlockModeRejectsWith422AndPersistsAuditReceipt() {
        String blockedPrompt = "Use AWS key AKIA1234567890ABCDEF and SSN 234-56-7890";
        RoutePromptRequest req =
                new RoutePromptRequest(
                        blockedPrompt, "idem-block-1", "BLOCK", 0.01, 1000, 0.75, 500, null);

        ResponseEntity<?> res = controller.createRoute(req, authRequest(tenantAOperatorToken));
        assertEquals(422, res.getStatusCode().value());

        Map<?, ?> body = assertInstanceOf(Map.class, res.getBody());
        assertEquals("DLP_BLOCKED", body.get("code"));
        assertEquals(2, body.get("findingsCount"));
        assertNotNull(body.get("traceId"));
        assertNotNull(body.get("routingReceiptHmac"));
        assertNotNull(body.get("auditChecksum"));

        ResponseEntity<?> usageRes = controller.getUsage(authRequest(tenantAViewerToken));
        assertEquals(HttpStatus.OK, usageRes.getStatusCode());
        Map<?, ?> usageBody = assertInstanceOf(Map.class, usageRes.getBody());
        AiRouterTenantUsage usage =
                assertInstanceOf(AiRouterTenantUsage.class, usageBody.get("usage"));
        assertEquals(1L, usage.blockedRoutes());
        assertEquals(2L, usage.totalDlpFindings());
    }

    @Test
    void idempotentReplayReturns200AndDivergentPayloadReturns409() {
        RoutePromptRequest first =
                new RoutePromptRequest(
                        "Extract table of contents from PDF.",
                        "idem-shared-key",
                        "BLOCK",
                        0.01,
                        1000,
                        0.80,
                        500,
                        null);

        ResponseEntity<?> created =
                controller.createRoute(first, authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        AiRoutingTraceRecord firstTrace = extractTrace(created);

        ResponseEntity<?> replayed =
                controller.createRoute(first, authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.OK, replayed.getStatusCode());
        assertEquals("true", replayed.getHeaders().getFirst("X-Idempotent-Replay"));
        AiRoutingTraceRecord replayedTrace = extractTrace(replayed);
        assertEquals(firstTrace.id(), replayedTrace.id());

        RoutePromptRequest divergent =
                new RoutePromptRequest(
                        "Completely different prompt with same idempotency key.",
                        "idem-shared-key",
                        "BLOCK",
                        0.01,
                        1000,
                        0.80,
                        500,
                        null);
        ResponseEntity<?> conflict =
                controller.createRoute(divergent, authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        Map<?, ?> conflictBody = assertInstanceOf(Map.class, conflict.getBody());
        assertEquals("IDEMPOTENCY_CONFLICT", conflictBody.get("code"));
    }

    @Test
    void optimisticLockUpdateMaintainsSha256AuditChainAndRejectsStaleVersion() {
        RoutePromptRequest req =
                new RoutePromptRequest(
                        "Generate executive summary.",
                        "idem-opt-1",
                        "BLOCK",
                        0.01,
                        1000,
                        0.80,
                        400,
                        null);
        AiRoutingTraceRecord created =
                extractTrace(controller.createRoute(req, authRequest(tenantAOperatorToken)));
        assertEquals(1L, created.version());

        ResponseEntity<?> updatedRes =
                controller.updateRouteState(
                        created.id(),
                        new UpdateTraceStateRequest("COMPLETED", 1L, "Downstream LLM succeeded"),
                        authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.OK, updatedRes.getStatusCode());
        AiRoutingTraceRecord updated = extractTrace(updatedRes);
        assertEquals("COMPLETED", updated.state());
        assertEquals(2L, updated.version());

        ResponseEntity<?> detailsRes =
                controller.getRoute(created.id(), authRequest(tenantAViewerToken));
        assertEquals(HttpStatus.OK, detailsRes.getStatusCode());
        Map<?, ?> detailsBody = assertInstanceOf(Map.class, detailsRes.getBody());
        assertEquals(Boolean.TRUE, detailsBody.get("receiptVerified"));
        assertEquals(Boolean.TRUE, detailsBody.get("auditChainVerified"));
        List<?> trail = assertInstanceOf(List.class, detailsBody.get("auditTrail"));
        assertEquals(2, trail.size());
        AiRoutingAuditTransition secondEntry =
                assertInstanceOf(AiRoutingAuditTransition.class, trail.get(1));
        assertEquals(created.auditChecksum(), secondEntry.previousHash());
        assertEquals(updated.auditChecksum(), secondEntry.entryHash());

        ResponseEntity<?> staleRes =
                controller.updateRouteState(
                        created.id(),
                        new UpdateTraceStateRequest("ARCHIVED", 1L, "Stale version write"),
                        authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.CONFLICT, staleRes.getStatusCode());
    }

    @Test
    void sseStreamAndCascadingDeleteWithoutResurrection() {
        RoutePromptRequest req =
                new RoutePromptRequest(
                        "Classify document clauses.",
                        "idem-sse-del",
                        "BLOCK",
                        0.01,
                        1000,
                        0.80,
                        300,
                        null);
        AiRoutingTraceRecord created =
                extractTrace(controller.createRoute(req, authRequest(tenantAOperatorToken)));

        ResponseEntity<?> streamRes =
                controller.streamRoute(created.id(), authRequest(tenantAViewerToken));
        assertEquals(HttpStatus.OK, streamRes.getStatusCode());
        assertEquals(MediaType.TEXT_EVENT_STREAM, streamRes.getHeaders().getContentType());
        assertInstanceOf(SseEmitter.class, streamRes.getBody());

        ResponseEntity<?> deleteRes =
                controller.deleteRoute(created.id(), authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.NO_CONTENT, deleteRes.getStatusCode());

        ResponseEntity<?> afterDelete =
                controller.getRoute(created.id(), authRequest(tenantAViewerToken));
        assertEquals(HttpStatus.NOT_FOUND, afterDelete.getStatusCode());
        assertTrue(repository.findAuditTrail("tenant-a", created.id()).isEmpty());
    }

    @Test
    void perTenantDegradedModeIsolatesTenantsAndRequiresAdmin() {
        ResponseEntity<?> forbiddenNonAdmin =
                controller.setDegradedMode(
                        new DegradedModeRequest(true, "Operator attempt"),
                        authRequest(tenantAOperatorToken));
        assertEquals(HttpStatus.FORBIDDEN, forbiddenNonAdmin.getStatusCode());

        ResponseEntity<?> enabled =
                controller.setDegradedMode(
                        new DegradedModeRequest(true, "Upstream outage"),
                        authRequest(tenantAAdminToken));
        assertEquals(HttpStatus.OK, enabled.getStatusCode());

        RoutePromptRequest reqA =
                new RoutePromptRequest(
                        "Parse invoice line items.",
                        "idem-deg-a",
                        "BLOCK",
                        0.01,
                        1000,
                        0.85,
                        500,
                        null);
        AiRoutingTraceRecord traceA =
                extractTrace(controller.createRoute(reqA, authRequest(tenantAOperatorToken)));
        assertTrue(traceA.degradedFallbackUsed());
        assertEquals(R38AiRouterService.LOCAL_FALLBACK_MODEL, traceA.selectedModel());
        assertEquals(R38AiRouterService.LOCAL_FALLBACK_PROVIDER, traceA.provider());

        RoutePromptRequest reqB =
                new RoutePromptRequest(
                        "Parse invoice line items.",
                        "idem-deg-b",
                        "BLOCK",
                        0.01,
                        1000,
                        0.85,
                        500,
                        null);
        AiRoutingTraceRecord traceB =
                extractTrace(controller.createRoute(reqB, authRequest(tenantBOperatorToken)));
        assertFalse(traceB.degradedFallbackUsed());
        assertFalse(R38AiRouterService.LOCAL_FALLBACK_MODEL.equals(traceB.selectedModel()));
    }

    @Test
    void failClosedAuthRejectsMissingInvalidCrossTenantHeaderMismatchAndViewerWrite() {
        RoutePromptRequest req =
                new RoutePromptRequest(
                        "Translate PDF abstract.",
                        "idem-auth-1",
                        "BLOCK",
                        0.01,
                        1000,
                        0.80,
                        300,
                        null);

        MockHttpServletRequest spoofedUnauth = new MockHttpServletRequest();
        spoofedUnauth.addHeader("X-Actor-Id", "spoofed-admin");
        spoofedUnauth.addHeader("X-Roles", "ADMIN");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.createRoute(req, spoofedUnauth).getStatusCode());

        MockHttpServletRequest badToken = new MockHttpServletRequest();
        badToken.addHeader("Authorization", "Bearer invalid.token.signature");
        assertEquals(HttpStatus.UNAUTHORIZED, controller.getUsage(badToken).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller.createRoute(req, authRequest(tenantAViewerToken)).getStatusCode());

        MockHttpServletRequest tenantMismatch = authRequest(tenantAOperatorToken);
        tenantMismatch.addHeader("X-Tenant-Id", "tenant-b");
        assertEquals(
                HttpStatus.FORBIDDEN, controller.createRoute(req, tenantMismatch).getStatusCode());

        AiRoutingTraceRecord tenantATrace =
                extractTrace(controller.createRoute(req, authRequest(tenantAOperatorToken)));
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .getRoute(tenantATrace.id(), authRequest(tenantBOperatorToken))
                        .getStatusCode());
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .deleteRoute(tenantATrace.id(), authRequest(tenantBOperatorToken))
                        .getStatusCode());
    }

    @Test
    void rejectsBlankPromptAndImpossibleConstraintsWith400() {
        RoutePromptRequest blankPrompt =
                new RoutePromptRequest("   ", "idem-blank", "BLOCK", 0.01, 1000, 0.80, 300, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createRoute(blankPrompt, authRequest(tenantAOperatorToken))
                        .getStatusCode());

        RoutePromptRequest impossible =
                new RoutePromptRequest(
                        "Valid prompt", "idem-impossible", "BLOCK", 0.000001, 10, 0.99, 5000, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createRoute(impossible, authRequest(tenantAOperatorToken))
                        .getStatusCode());
    }

    private static MockHttpServletRequest authRequest(String bearerToken) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + bearerToken);
        return request;
    }

    private static AiRoutingTraceRecord extractTrace(ResponseEntity<?> response) {
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        return assertInstanceOf(AiRoutingTraceRecord.class, body.get("trace"));
    }
}
