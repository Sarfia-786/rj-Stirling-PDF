package stirling.software.SPDF.r25flags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r25flags.R25FlagsModels.CreateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.EvaluateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.FeatureFlagRecord;
import stirling.software.SPDF.r25flags.R25FlagsModels.FlagEvaluationResult;
import stirling.software.SPDF.r25flags.R25FlagsModels.UpdateFlagRequest;
import stirling.software.SPDF.r25flags.R25FlagsModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R25FlagsProductionTest {

    private static final String TEST_SECRET =
            "r43-f25-production-test-hmac-secret-key-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R25FlagsRepository repository;
    private R25FlagsService service;
    private R25FlagsController controller;

    private String tenantAAdminToken;
    private String tenantAViewerToken;
    private String tenantBAdminToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R25FlagsRepository(objectMapper);
        service = new R25FlagsService(repository, objectMapper);
        controller = new R25FlagsController(authGuard, service);

        tenantAAdminToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBAdminToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user-admin-b", Set.of("ADMIN"), Duration.ofHours(1));
    }

    private MockHttpServletRequest requestWithBearer(String bearerToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        if (bearerToken != null) {
            req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
        }
        return req;
    }

    @Test
    void unauthenticatedAndSpoofedHeadersReturn401() {
        MockHttpServletRequest unauthReq = new MockHttpServletRequest();
        unauthReq.addHeader("X-Tenant-Id", "tenant-a");
        unauthReq.addHeader("X-User-Id", "spoofed-admin");
        unauthReq.addHeader("X-Roles", "ADMIN");

        ResponseEntity<?> listResp = controller.listFlags(unauthReq);
        assertEquals(401, listResp.getStatusCode().value());
        assertEquals("no-store", listResp.getHeaders().getCacheControl());

        ResponseEntity<?> createResp =
                controller.createFlag(
                        unauthReq,
                        "idem-unauth-1",
                        new CreateFlagRequest(
                                "pdf.ocr.v2",
                                "OCR rollout",
                                true,
                                50.0,
                                Map.of(),
                                List.of("v2"),
                                "s1"));
        assertEquals(401, createResp.getStatusCode().value());
        assertEquals("no-store", createResp.getHeaders().getCacheControl());
    }

    @Test
    void viewerWriteAndCrossTenantAccessReturn403() {
        // VIEWER cannot create a flag
        ResponseEntity<?> viewerCreate =
                controller.createFlag(
                        requestWithBearer(tenantAViewerToken),
                        "idem-viewer-1",
                        new CreateFlagRequest(
                                "pdf.viewer.block",
                                "Blocked write",
                                true,
                                25.0,
                                Map.of(),
                                List.of("on"),
                                "salt-v"));
        assertEquals(403, viewerCreate.getStatusCode().value());

        // Tenant A ADMIN creates flag
        ResponseEntity<?> created =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-tenant-a-1",
                        new CreateFlagRequest(
                                "pdf.tenant.iso",
                                "Tenant isolation",
                                true,
                                50.0,
                                Map.of(),
                                List.of("control", "treatment"),
                                "salt-iso"));
        assertEquals(201, created.getStatusCode().value());
        FeatureFlagRecord flag = assertInstanceOf(FeatureFlagRecord.class, created.getBody());

        // VIEWER cannot PATCH or DELETE
        ResponseEntity<?> viewerPatch =
                controller.updateFlag(
                        requestWithBearer(tenantAViewerToken),
                        flag.id(),
                        new UpdateFlagRequest(null, false, null, null, null, null, 1L));
        assertEquals(403, viewerPatch.getStatusCode().value());

        ResponseEntity<?> viewerDelete =
                controller.deleteFlag(requestWithBearer(tenantAViewerToken), flag.id());
        assertEquals(403, viewerDelete.getStatusCode().value());

        // Tenant B ADMIN cannot read, update, evaluate, or delete Tenant A's flag
        assertEquals(
                403,
                controller
                        .getFlag(requestWithBearer(tenantBAdminToken), flag.id())
                        .getStatusCode()
                        .value());
        assertEquals(
                403,
                controller
                        .updateFlag(
                                requestWithBearer(tenantBAdminToken),
                                flag.id(),
                                new UpdateFlagRequest(null, false, null, null, null, null, 1L))
                        .getStatusCode()
                        .value());
        assertEquals(
                403,
                controller
                        .evaluateFlag(
                                requestWithBearer(tenantBAdminToken),
                                flag.id(),
                                new EvaluateFlagRequest("subject-1", Map.of()))
                        .getStatusCode()
                        .value());
        assertEquals(
                403,
                controller
                        .deleteFlag(requestWithBearer(tenantBAdminToken), flag.id())
                        .getStatusCode()
                        .value());

        // Spoofed X-Tenant-Id contradicting Bearer token returns 403
        MockHttpServletRequest spoofedTenantReq = requestWithBearer(tenantAAdminToken);
        spoofedTenantReq.addHeader("X-Tenant-Id", "tenant-b");
        assertEquals(403, controller.listFlags(spoofedTenantReq).getStatusCode().value());
    }

    @Test
    void deterministicSha256StickyBucketingIsConsistent() {
        ResponseEntity<?> created =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-sticky-1",
                        new CreateFlagRequest(
                                "pdf.editor.sticky",
                                "Sticky rollout",
                                true,
                                50.0,
                                Map.of(),
                                List.of("variant-a", "variant-b", "variant-c"),
                                "fixed-salt-2026"));
        assertEquals(201, created.getStatusCode().value());
        FeatureFlagRecord flag = assertInstanceOf(FeatureFlagRecord.class, created.getBody());

        double expectedBucket =
                R25FlagsService.computeStickyBucket(
                        "fixed-salt-2026", "pdf.editor.sticky", "org-user-42");
        assertTrue(expectedBucket >= 0.0 && expectedBucket < 100.0);

        FlagEvaluationResult first = null;
        for (int i = 0; i < 5; i++) {
            ResponseEntity<?> evalResp =
                    controller.evaluateFlag(
                            requestWithBearer(tenantAViewerToken),
                            flag.id(),
                            new EvaluateFlagRequest("org-user-42", Map.of()));
            assertEquals(200, evalResp.getStatusCode().value());
            assertEquals("no-store", evalResp.getHeaders().getCacheControl());
            FlagEvaluationResult current =
                    assertInstanceOf(FlagEvaluationResult.class, evalResp.getBody());
            assertEquals(expectedBucket, current.bucket());
            if (first == null) {
                first = current;
            } else {
                assertEquals(first.bucket(), current.bucket());
                assertEquals(first.matched(), current.matched());
                assertEquals(first.variant(), current.variant());
                assertEquals(first.reason(), current.reason());
            }
        }
    }

    @Test
    void rolloutZeroVsHundredKillSwitchAndTargetingOverrides() {
        // Create flag at 0% rollout with enterprise targeting override
        ResponseEntity<?> created =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-rollout-1",
                        new CreateFlagRequest(
                                "pdf.ai.redaction",
                                "Controlled rollout",
                                true,
                                0.0,
                                Map.of("plan", "enterprise", "_variant", "enterprise-beta"),
                                List.of("standard-on"),
                                "salt-r"));
        assertEquals(201, created.getStatusCode().value());
        FeatureFlagRecord flag = assertInstanceOf(FeatureFlagRecord.class, created.getBody());

        // 0% rollout without matching attributes -> miss
        FlagEvaluationResult zeroMiss =
                assertInstanceOf(
                        FlagEvaluationResult.class,
                        controller
                                .evaluateFlag(
                                        requestWithBearer(tenantAViewerToken),
                                        flag.id(),
                                        new EvaluateFlagRequest(
                                                "free-user-1", Map.of("plan", "free")))
                                .getBody());
        assertFalse(zeroMiss.matched());
        assertEquals("off", zeroMiss.variant());
        assertEquals("ROLLOUT_MISS", zeroMiss.reason());

        // 0% rollout WITH exact-match targetingAttributes -> override match
        FlagEvaluationResult overrideMatch =
                assertInstanceOf(
                        FlagEvaluationResult.class,
                        controller
                                .evaluateFlag(
                                        requestWithBearer(tenantAViewerToken),
                                        flag.id(),
                                        new EvaluateFlagRequest(
                                                "ent-user-1", Map.of("plan", "enterprise")))
                                .getBody());
        assertTrue(overrideMatch.matched());
        assertEquals("enterprise-beta", overrideMatch.variant());
        assertEquals("TARGETING_OVERRIDE", overrideMatch.reason());

        // Update to 100% rollout -> regular user now matches
        ResponseEntity<?> updated100 =
                controller.updateFlag(
                        requestWithBearer(tenantAAdminToken),
                        flag.id(),
                        new UpdateFlagRequest(null, true, 100.0, null, null, null, 1L));
        assertEquals(200, updated100.getStatusCode().value());

        FlagEvaluationResult fullMatch =
                assertInstanceOf(
                        FlagEvaluationResult.class,
                        controller
                                .evaluateFlag(
                                        requestWithBearer(tenantAViewerToken),
                                        flag.id(),
                                        new EvaluateFlagRequest(
                                                "free-user-1", Map.of("plan", "free")))
                                .getBody());
        assertTrue(fullMatch.matched());
        assertEquals("standard-on", fullMatch.variant());
        assertEquals("ROLLOUT_MATCH", fullMatch.reason());

        // Kill-switch (enabled = false) overrides BOTH 100% rollout AND targetingAttributes
        ResponseEntity<?> killed =
                controller.updateFlag(
                        requestWithBearer(tenantAAdminToken),
                        flag.id(),
                        new UpdateFlagRequest(null, false, 100.0, null, null, null, 2L));
        assertEquals(200, killed.getStatusCode().value());

        FlagEvaluationResult killSwitchResult =
                assertInstanceOf(
                        FlagEvaluationResult.class,
                        controller
                                .evaluateFlag(
                                        requestWithBearer(tenantAViewerToken),
                                        flag.id(),
                                        new EvaluateFlagRequest(
                                                "ent-user-1", Map.of("plan", "enterprise")))
                                .getBody());
        assertFalse(killSwitchResult.matched());
        assertEquals("off", killSwitchResult.variant());
        assertEquals("KILL_SWITCH", killSwitchResult.reason());
    }

    @Test
    void invalidRolloutPercentageAndBadInputsReturn400() {
        ResponseEntity<?> negative =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-bad-1",
                        new CreateFlagRequest(
                                "pdf.bad.neg", "Bad", true, -0.1, Map.of(), List.of("on"), "s"));
        assertEquals(400, negative.getStatusCode().value());

        ResponseEntity<?> overHundred =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-bad-2",
                        new CreateFlagRequest(
                                "pdf.bad.over", "Bad", true, 100.01, Map.of(), List.of("on"), "s"));
        assertEquals(400, overHundred.getStatusCode().value());

        ResponseEntity<?> nanRollout =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-bad-3",
                        new CreateFlagRequest(
                                "pdf.bad.nan",
                                "Bad",
                                true,
                                Double.NaN,
                                Map.of(),
                                List.of("on"),
                                "s"));
        assertEquals(400, nanRollout.getStatusCode().value());

        ResponseEntity<?> badKey =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-bad-4",
                        new CreateFlagRequest(
                                "bad key!", "Bad", true, 10.0, Map.of(), List.of("on"), "s"));
        assertEquals(400, badKey.getStatusCode().value());
    }

    @Test
    void idempotencyReplayReturns200AndDivergentPayloadReturns409() {
        CreateFlagRequest original =
                new CreateFlagRequest(
                        "pdf.idem.flag",
                        "Idempotent flag",
                        true,
                        35.0,
                        Map.of("region", "eu"),
                        List.of("v1"),
                        "salt-idem");

        ResponseEntity<?> first =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken), "idem-key-shared", original);
        assertEquals(201, first.getStatusCode().value());
        FeatureFlagRecord firstFlag = assertInstanceOf(FeatureFlagRecord.class, first.getBody());

        // Exact replay returns 200 with same ID
        ResponseEntity<?> replay =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken), "idem-key-shared", original);
        assertEquals(200, replay.getStatusCode().value());
        FeatureFlagRecord replayFlag = assertInstanceOf(FeatureFlagRecord.class, replay.getBody());
        assertEquals(firstFlag.id(), replayFlag.id());

        // Divergent payload with same idempotency key returns 409 IDEMPOTENCY_CONFLICT
        CreateFlagRequest divergent =
                new CreateFlagRequest(
                        "pdf.idem.flag",
                        "Idempotent flag",
                        true,
                        80.0,
                        Map.of("region", "eu"),
                        List.of("v1"),
                        "salt-idem");
        ResponseEntity<?> conflict =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken), "idem-key-shared", divergent);
        assertEquals(409, conflict.getStatusCode().value());
        Map<?, ?> errorBody = assertInstanceOf(Map.class, conflict.getBody());
        assertEquals("IDEMPOTENCY_CONFLICT", errorBody.get("code"));
    }

    @Test
    void optimisticLockingVersionConflictReturns409() {
        ResponseEntity<?> created =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-optlock-1",
                        new CreateFlagRequest(
                                "pdf.optlock",
                                "Versioned flag",
                                true,
                                10.0,
                                Map.of(),
                                List.of("on"),
                                "salt-v1"));
        FeatureFlagRecord flag = assertInstanceOf(FeatureFlagRecord.class, created.getBody());
        assertEquals(1L, flag.version());

        // Valid update with expectedVersion=1 -> version becomes 2
        ResponseEntity<?> okUpdate =
                controller.updateFlag(
                        requestWithBearer(tenantAAdminToken),
                        flag.id(),
                        new UpdateFlagRequest("Updated", true, 40.0, null, null, null, 1L));
        assertEquals(200, okUpdate.getStatusCode().value());
        FeatureFlagRecord v2 = assertInstanceOf(FeatureFlagRecord.class, okUpdate.getBody());
        assertEquals(2L, v2.version());

        // Stale update with expectedVersion=1 -> 409 VERSION_CONFLICT
        ResponseEntity<?> staleUpdate =
                controller.updateFlag(
                        requestWithBearer(tenantAAdminToken),
                        flag.id(),
                        new UpdateFlagRequest("Stale", true, 90.0, null, null, null, 1L));
        assertEquals(409, staleUpdate.getStatusCode().value());
        Map<?, ?> errorBody = assertInstanceOf(Map.class, staleUpdate.getBody());
        assertEquals("VERSION_CONFLICT", errorBody.get("code"));
    }

    @Test
    void cascadingDeleteRemovesEvaluationsAndPreservesImmutableUsageLedger() {
        ResponseEntity<?> created =
                controller.createFlag(
                        requestWithBearer(tenantAAdminToken),
                        "idem-cascade-1",
                        new CreateFlagRequest(
                                "pdf.cascade.test",
                                "Cascade test",
                                true,
                                100.0,
                                Map.of(),
                                List.of("on"),
                                "salt-c"));
        FeatureFlagRecord flag = assertInstanceOf(FeatureFlagRecord.class, created.getBody());

        // Evaluate twice
        assertEquals(
                200,
                controller
                        .evaluateFlag(
                                requestWithBearer(tenantAAdminToken),
                                flag.id(),
                                new EvaluateFlagRequest("subj-1", Map.of()))
                        .getStatusCode()
                        .value());
        assertEquals(
                200,
                controller
                        .evaluateFlag(
                                requestWithBearer(tenantAAdminToken),
                                flag.id(),
                                new EvaluateFlagRequest("subj-2", Map.of()))
                        .getStatusCode()
                        .value());

        PlatformAuthPrincipal principalA =
                authGuard.requireRead(requestWithBearer(tenantAAdminToken), null);
        assertEquals(2, service.listEvaluations(principalA, flag.id()).size());

        // Delete flag -> cascades evaluations
        ResponseEntity<?> deleted =
                controller.deleteFlag(requestWithBearer(tenantAAdminToken), flag.id());
        assertEquals(200, deleted.getStatusCode().value());
        assertEquals(
                404,
                controller
                        .getFlag(requestWithBearer(tenantAAdminToken), flag.id())
                        .getStatusCode()
                        .value());
        assertTrue(service.listEvaluations(principalA, flag.id()).isEmpty());

        // Immutable usage ledger still holds CREATED + 2 EVALUATED + DELETED = 4 entries
        ResponseEntity<?> usageResp = controller.listUsage(requestWithBearer(tenantAAdminToken));
        assertEquals(200, usageResp.getStatusCode().value());
        List<?> usage = assertInstanceOf(List.class, usageResp.getBody());
        assertEquals(4, usage.size());
        List<String> actions = usage.stream().map(u -> ((UsageLedgerRecord) u).action()).toList();
        assertTrue(actions.contains("FLAG_CREATED"));
        assertTrue(actions.contains("FLAG_EVALUATED"));
        assertTrue(actions.contains("FLAG_DELETED"));
    }

    @Test
    void perTenantRateLimitReturns429AndSseStreamSetsNoStore() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC);
        R25FlagsService tightService =
                new R25FlagsService(repository, objectMapper, fixedClock, 2.0, 0.0);
        R25FlagsController tightController = new R25FlagsController(authGuard, tightService);

        // First two requests for tenant-a succeed
        assertEquals(
                200,
                tightController
                        .listFlags(requestWithBearer(tenantAAdminToken))
                        .getStatusCode()
                        .value());
        assertEquals(
                200,
                tightController
                        .listFlags(requestWithBearer(tenantAAdminToken))
                        .getStatusCode()
                        .value());

        // Third request for tenant-a hits 429 with Retry-After header
        ResponseEntity<?> rateLimited =
                tightController.listFlags(requestWithBearer(tenantAAdminToken));
        assertEquals(429, rateLimited.getStatusCode().value());
        assertNotNull(rateLimited.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertEquals("no-store", rateLimited.getHeaders().getCacheControl());
        Map<?, ?> body = assertInstanceOf(Map.class, rateLimited.getBody());
        assertEquals("RATE_LIMIT_EXCEEDED", body.get("code"));

        // Tenant-b has its own independent token bucket and still succeeds
        assertEquals(
                200,
                tightController
                        .listFlags(requestWithBearer(tenantBAdminToken))
                        .getStatusCode()
                        .value());

        // SSE stream returns emitter and sets Cache-Control: no-store
        MockHttpServletResponse sseResponse = new MockHttpServletResponse();
        SseEmitter emitter =
                controller.streamEvents(requestWithBearer(tenantAViewerToken), sseResponse);
        assertNotNull(emitter);
        assertEquals("no-store", sseResponse.getHeader(HttpHeaders.CACHE_CONTROL));
    }
}
