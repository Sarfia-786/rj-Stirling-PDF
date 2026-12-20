package stirling.software.SPDF.r22rebac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r22rebac.R22RebacModels.CheckPermissionRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.DegradedModeRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacAuditTransition;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacDecisionRecord;
import stirling.software.SPDF.r22rebac.R22RebacModels.RebacTenantUsage;
import stirling.software.SPDF.r22rebac.R22RebacModels.ResolveIncidentRequest;
import stirling.software.SPDF.r22rebac.R22RebacModels.WriteTupleRequest;

import tools.jackson.databind.ObjectMapper;

class R22RebacProductionTest {

    private static final byte[] TEST_HMAC_KEY =
            "r22-authzed-rebac-production-test-signing-key-32bytes!"
                    .getBytes(StandardCharsets.UTF_8);

    private ObjectMapper objectMapper;
    private Clock fixedClock;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R22RebacRepository repository;
    private R22RebacService service;
    private R22RebacController controller;

    private String tenantAOperatorToken;
    private String tenantAAdminToken;
    private String tenantAViewerToken;
    private String tenantBOperatorToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        fixedClock = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);
        tokenCodec = new PlatformTokenCodec(TEST_HMAC_KEY, objectMapper, fixedClock);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R22RebacRepository((javax.sql.DataSource) null);
        service = new R22RebacService(repository, objectMapper, TEST_HMAC_KEY, 4, 0.0, fixedClock);
        controller = new R22RebacController(authGuard, service);

        tenantAOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user:alice", Set.of("OPERATOR"), Duration.ofHours(1));
        tenantAAdminToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user:admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user:viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user:bob", Set.of("OPERATOR"), Duration.ofHours(1));
    }

    @Test
    void fullLifecycleRebacInheritanceCryptoIdempotencyOptimisticLockSseDeleteAndUsage() {
        MockHttpServletRequest writeReq = bearerRequest(tenantAOperatorToken, "tenant-a");
        ResponseEntity<Map<String, Object>> tupleResp =
                controller.writeTuple(
                        writeReq,
                        new WriteTupleRequest("document", "pdf-42", "owner", "user:alice"));
        assertEquals(201, tupleResp.getStatusCode().value());
        assertNotNull(tupleResp.getBody());
        String zedToken = (String) tupleResp.getBody().get("zedToken");
        assertTrue(service.verifyZedToken(zedToken, "tenant-a"));
        assertFalse(service.verifyZedToken(zedToken, "tenant-b"));
        assertFalse(service.verifyZedToken(zedToken + "tampered", "tenant-a"));

        CheckPermissionRequest viewerCheck =
                new CheckPermissionRequest(
                        "idem-check-1", "document", "pdf-42", "viewer", "user:alice", zedToken);
        ResponseEntity<Map<String, Object>> checkResp =
                controller.evaluateCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"), viewerCheck);
        assertEquals(201, checkResp.getStatusCode().value());
        RebacDecisionRecord record = (RebacDecisionRecord) checkResp.getBody().get("record");
        assertTrue(record.allowed(), "owner relation must transitively imply viewer");
        assertEquals(false, checkResp.getBody().get("replayed"));
        assertEquals(1L, record.version());
        assertEquals("OPEN", record.state());
        assertEquals(64, record.auditChecksum().length());
        assertTrue(service.verifyAuditChain(record.auditTrail()));
        assertTrue(service.verifyZedToken(record.zedToken(), "tenant-a"));

        ResponseEntity<Map<String, Object>> replayResp =
                controller.evaluateCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"), viewerCheck);
        assertEquals(200, replayResp.getStatusCode().value());
        assertEquals(true, replayResp.getBody().get("replayed"));
        RebacDecisionRecord replayed = (RebacDecisionRecord) replayResp.getBody().get("record");
        assertEquals(record.id(), replayed.id());

        ResponseEntity<Map<String, Object>> resolveResp =
                controller.resolveCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        record.id(),
                        new ResolveIncidentRequest(1L, "RESOLVED", "Verified owner grant"));
        assertEquals(200, resolveResp.getStatusCode().value());
        RebacDecisionRecord resolved = (RebacDecisionRecord) resolveResp.getBody().get("record");
        assertEquals(2L, resolved.version());
        assertEquals("RESOLVED", resolved.state());
        assertEquals(2, resolved.auditTrail().size());
        assertTrue(service.verifyAuditChain(resolved.auditTrail()));

        RebacAuditTransition tampered =
                new RebacAuditTransition(
                        resolved.auditTrail().get(1).auditId(),
                        resolved.auditTrail().get(1).incidentId(),
                        resolved.auditTrail().get(1).tenantId(),
                        resolved.auditTrail().get(1).fromState(),
                        "SUPPRESSED",
                        resolved.auditTrail().get(1).actorId(),
                        resolved.auditTrail().get(1).eventType(),
                        resolved.auditTrail().get(1).reason(),
                        resolved.auditTrail().get(1).previousChecksum(),
                        resolved.auditTrail().get(1).entryChecksum(),
                        resolved.auditTrail().get(1).occurredAt());
        assertFalse(service.verifyAuditChain(List.of(resolved.auditTrail().get(0), tampered)));

        ResponseEntity<SseEmitter> sseResp =
                controller.streamCheck(bearerRequest(tenantAViewerToken, "tenant-a"), record.id());
        assertEquals(200, sseResp.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, sseResp.getHeaders().getContentType());
        assertNotNull(sseResp.getBody());

        ResponseEntity<Map<String, Object>> deleteResp =
                controller.deleteCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"), record.id());
        assertEquals(200, deleteResp.getStatusCode().value());
        assertEquals(true, deleteResp.getBody().get("deleted"));

        ResponseEntity<Map<String, Object>> afterDelete =
                controller.getCheck(bearerRequest(tenantAViewerToken, "tenant-a"), record.id());
        assertEquals(404, afterDelete.getStatusCode().value());
        assertTrue(repository.findAuditTrail(record.id(), "tenant-a").isEmpty());

        ResponseEntity<Map<String, Object>> usageResp =
                controller.getUsage(bearerRequest(tenantAViewerToken, "tenant-a"));
        assertEquals(200, usageResp.getStatusCode().value());
        RebacTenantUsage usage = (RebacTenantUsage) usageResp.getBody().get("usage");
        assertEquals("tenant-a", usage.tenantId());
        assertEquals(1L, usage.totalChecks());
        assertEquals(1L, usage.allowedChecks());
        assertEquals(0L, usage.deniedChecks());
        assertEquals(1L, usage.activeTuples());
        assertEquals(1L, usage.resolvedRecords());
        assertEquals(1L, usage.deletedRecords());
        assertFalse(usage.degradedMode());
    }

    @Test
    void rejectsUnauthenticatedSpoofedHeadersAndForbiddenRoles() {
        MockHttpServletRequest spoofedReq = new MockHttpServletRequest();
        spoofedReq.addHeader("X-Actor-Id", "user:spoofed");
        spoofedReq.addHeader("X-User-Id", "user:spoofed");
        spoofedReq.addHeader("X-Roles", "ADMIN,OWNER");
        ResponseEntity<Map<String, Object>> missingAuth = controller.getUsage(spoofedReq);
        assertEquals(401, missingAuth.getStatusCode().value());

        MockHttpServletRequest badTokenReq = new MockHttpServletRequest();
        badTokenReq.addHeader("Authorization", "Bearer stirling_v2.invalid.signature");
        ResponseEntity<Map<String, Object>> invalidAuth = controller.getUsage(badTokenReq);
        assertEquals(401, invalidAuth.getStatusCode().value());

        ResponseEntity<Map<String, Object>> tenantHeaderMismatch =
                controller.getUsage(bearerRequest(tenantAViewerToken, "tenant-b"));
        assertEquals(403, tenantHeaderMismatch.getStatusCode().value());
        assertEquals(
                PlatformAuthGuard.CODE_TENANT_HEADER_MISMATCH,
                tenantHeaderMismatch.getBody().get("code"));

        ResponseEntity<Map<String, Object>> viewerWrite =
                controller.writeTuple(
                        bearerRequest(tenantAViewerToken, "tenant-a"),
                        new WriteTupleRequest("document", "pdf-1", "viewer", "user:viewer-a"));
        assertEquals(403, viewerWrite.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, viewerWrite.getBody().get("code"));

        ResponseEntity<Map<String, Object>> nonAdminDegraded =
                controller.toggleDegradedMode(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new DegradedModeRequest(true, "unauthorized"));
        assertEquals(403, nonAdminDegraded.getStatusCode().value());
    }

    @Test
    void enforcesCrossTenantIdorProtectionAndValidationAndConflicts() {
        controller.writeTuple(
                bearerRequest(tenantAOperatorToken, "tenant-a"),
                new WriteTupleRequest("document", "secret-doc", "owner", "user:alice"));
        ResponseEntity<Map<String, Object>> checkA =
                controller.evaluateCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new CheckPermissionRequest(
                                "idem-idor-1",
                                "document",
                                "secret-doc",
                                "owner",
                                "user:alice",
                                null));
        RebacDecisionRecord recordA = (RebacDecisionRecord) checkA.getBody().get("record");

        ResponseEntity<Map<String, Object>> crossTenantRead =
                controller.getCheck(bearerRequest(tenantBOperatorToken, "tenant-b"), recordA.id());
        assertEquals(403, crossTenantRead.getStatusCode().value());

        ResponseEntity<Map<String, Object>> crossTenantResolve =
                controller.resolveCheck(
                        bearerRequest(tenantBOperatorToken, "tenant-b"),
                        recordA.id(),
                        new ResolveIncidentRequest(1L, "RESOLVED", "idor attempt"));
        assertEquals(403, crossTenantResolve.getStatusCode().value());

        ResponseEntity<Map<String, Object>> crossTenantDelete =
                controller.deleteCheck(
                        bearerRequest(tenantBOperatorToken, "tenant-b"), recordA.id());
        assertEquals(403, crossTenantDelete.getStatusCode().value());

        assertThrows(
                R22RebacService.ForbiddenTenantException.class,
                () ->
                        controller.streamCheck(
                                bearerRequest(tenantBOperatorToken, "tenant-b"), recordA.id()));

        assertThrows(
                PlatformAuthException.class,
                () -> controller.streamCheck(new MockHttpServletRequest(), recordA.id()));

        ResponseEntity<Map<String, Object>> badRelation =
                controller.writeTuple(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new WriteTupleRequest("document", "doc-1", "superadmin", "user:alice"));
        assertEquals(400, badRelation.getStatusCode().value());

        ResponseEntity<Map<String, Object>> badWildcard =
                controller.writeTuple(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new WriteTupleRequest("document", "*", "viewer", "user:alice"));
        assertEquals(400, badWildcard.getStatusCode().value());

        ResponseEntity<Map<String, Object>> divergentIdem =
                controller.evaluateCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new CheckPermissionRequest(
                                "idem-idor-1",
                                "document",
                                "different-doc",
                                "owner",
                                "user:alice",
                                null));
        assertEquals(409, divergentIdem.getStatusCode().value());
        assertEquals("IDEMPOTENCY_CONFLICT", divergentIdem.getBody().get("code"));

        ResponseEntity<Map<String, Object>> staleVersion =
                controller.resolveCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        recordA.id(),
                        new ResolveIncidentRequest(99L, "RESOLVED", "stale"));
        assertEquals(409, staleVersion.getStatusCode().value());
        assertEquals("OPTIMISTIC_LOCK_CONFLICT", staleVersion.getBody().get("code"));
    }

    @Test
    void enforcesPerTenantTokenBucketIsolationAndSes2DegradedModeIsolation() {
        for (int i = 0; i < 4; i++) {
            ResponseEntity<Map<String, Object>> resp =
                    controller.evaluateCheck(
                            bearerRequest(tenantAOperatorToken, "tenant-a"),
                            new CheckPermissionRequest(
                                    "burst-a-" + i,
                                    "document",
                                    "doc-" + i,
                                    "viewer",
                                    "user:alice",
                                    null));
            assertEquals(201, resp.getStatusCode().value());
        }

        ResponseEntity<Map<String, Object>> rateLimitedA =
                controller.evaluateCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new CheckPermissionRequest(
                                "burst-a-overflow",
                                "document",
                                "doc-overflow",
                                "viewer",
                                "user:alice",
                                null));
        assertEquals(429, rateLimitedA.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", rateLimitedA.getBody().get("code"));
        assertNotNull(rateLimitedA.getHeaders().getFirst("Retry-After"));

        ResponseEntity<Map<String, Object>> unaffectedB =
                controller.writeTuple(
                        bearerRequest(tenantBOperatorToken, "tenant-b"),
                        new WriteTupleRequest("document", "doc-b", "editor", "user:bob"));
        assertEquals(201, unaffectedB.getStatusCode().value());

        R22RebacService degradedService =
                new R22RebacService(repository, objectMapper, TEST_HMAC_KEY, 10, 0.0, fixedClock);
        R22RebacController degradedController = new R22RebacController(authGuard, degradedService);

        degradedController.writeTuple(
                bearerRequest(tenantAOperatorToken, "tenant-a"),
                new WriteTupleRequest("document", "cached-doc", "editor", "user:alice"));

        ResponseEntity<Map<String, Object>> enableDegraded =
                degradedController.toggleDegradedMode(
                        bearerRequest(tenantAAdminToken, "tenant-a"),
                        new DegradedModeRequest(true, "Primary SpiceDB unavailable"));
        assertEquals(200, enableDegraded.getStatusCode().value());
        assertEquals(true, enableDegraded.getBody().get("degradedMode"));

        ResponseEntity<Map<String, Object>> blockedWriteA =
                degradedController.writeTuple(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new WriteTupleRequest("document", "new-doc", "owner", "user:alice"));
        assertEquals(503, blockedWriteA.getStatusCode().value());
        assertEquals("DEGRADED_READ_ONLY", blockedWriteA.getBody().get("code"));

        ResponseEntity<Map<String, Object>> cachedAllowedA =
                degradedController.evaluateCheck(
                        bearerRequest(tenantAOperatorToken, "tenant-a"),
                        new CheckPermissionRequest(
                                "deg-a-1", "document", "cached-doc", "viewer", "user:alice", null));
        assertEquals(201, cachedAllowedA.getStatusCode().value());
        RebacDecisionRecord fallbackRec =
                (RebacDecisionRecord) cachedAllowedA.getBody().get("record");
        assertTrue(fallbackRec.allowed());
        assertTrue(fallbackRec.degradedFallbackUsed());

        ResponseEntity<Map<String, Object>> liveWriteB =
                degradedController.writeTuple(
                        bearerRequest(tenantBOperatorToken, "tenant-b"),
                        new WriteTupleRequest("document", "live-doc-b", "owner", "user:bob"));
        assertEquals(201, liveWriteB.getStatusCode().value());

        ResponseEntity<Map<String, Object>> liveCheckB =
                degradedController.evaluateCheck(
                        bearerRequest(tenantBOperatorToken, "tenant-b"),
                        new CheckPermissionRequest(
                                "live-b-1", "document", "live-doc-b", "viewer", "user:bob", null));
        assertEquals(201, liveCheckB.getStatusCode().value());
        RebacDecisionRecord liveRecB = (RebacDecisionRecord) liveCheckB.getBody().get("record");
        assertTrue(liveRecB.allowed());
        assertFalse(liveRecB.degradedFallbackUsed());
    }

    private static MockHttpServletRequest bearerRequest(String token, String tenantHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        if (tenantHeader != null) {
            req.addHeader("X-Tenant-Id", tenantHeader);
        }
        return req;
    }
}
