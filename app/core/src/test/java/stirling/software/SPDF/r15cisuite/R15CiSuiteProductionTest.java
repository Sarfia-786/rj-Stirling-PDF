package stirling.software.SPDF.r15cisuite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiQualitySnapshotRecord;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiStageNode;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CreateSnapshotRequest;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UpdateSnapshotRequest;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production verification tests for Feature R43-F15 (Automated Contract, Load & Regression CI
 * Suite).
 */
class R15CiSuiteProductionTest {

    private static final String TENANT_ALPHA = "tenant-alpha";
    private static final String TENANT_BETA = "tenant-beta";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R15CiSuiteRepository repository;
    private R15CiSuiteService service;
    private R15CiSuiteController controller;
    private Clock fixedClock;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        byte[] signingKey = new byte[32];
        new SecureRandom().nextBytes(signingKey);
        fixedClock = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);
        tokenCodec = new PlatformTokenCodec(signingKey, objectMapper, fixedClock);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R15CiSuiteRepository(objectMapper);
        service = new R15CiSuiteService(repository, objectMapper, fixedClock, 60, 1.0);
        controller = new R15CiSuiteController(authGuard, service);
    }

    @Test
    void missingAuthAndSpoofedHeadersReturn401() {
        MockHttpServletRequest unauthenticated =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/ci-quality");
        unauthenticated.addHeader("X-Tenant-Id", TENANT_ALPHA);
        unauthenticated.addHeader("X-User-Id", "spoofed-admin");
        unauthenticated.addHeader("X-Roles", "ADMIN");

        ResponseEntity<Map<String, Object>> listResp = controller.listSnapshots(unauthenticated);
        assertEquals(401, listResp.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", listResp.getBody().get("code"));
        assertTrue(listResp.getHeaders().getCacheControl().contains("no-store"));

        MockHttpServletRequest forgedBearer =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/ci-quality");
        forgedBearer.addHeader("Authorization", "Bearer stirling_v2.forgedpayload.forgedsig");
        ResponseEntity<Map<String, Object>> postResp =
                controller.createSnapshot(
                        forgedBearer, "idem-forged", validPassingRequest("abc1234"));
        assertEquals(401, postResp.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", postResp.getBody().get("code"));
    }

    @Test
    void crossTenantMismatchAndViewerWriteReturn403() {
        String alphaEditorToken =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "editor-1", Set.of("EDITOR"), Duration.ofHours(1));
        String alphaViewerToken =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "viewer-1", Set.of("VIEWER"), Duration.ofHours(1));
        String betaEditorToken =
                tokenCodec.issueBearerToken(
                        TENANT_BETA, "editor-2", Set.of("EDITOR"), Duration.ofHours(1));

        // 1. X-Tenant-Id header mismatch -> 403
        MockHttpServletRequest mismatchReq = authedRequest("GET", alphaEditorToken);
        mismatchReq.addHeader("X-Tenant-Id", TENANT_BETA);
        ResponseEntity<Map<String, Object>> mismatchResp = controller.listSnapshots(mismatchReq);
        assertEquals(403, mismatchResp.getStatusCode().value());
        assertEquals("TENANT_HEADER_MISMATCH", mismatchResp.getBody().get("code"));

        // 2. VIEWER attempting write -> 403
        MockHttpServletRequest viewerPost = authedRequest("POST", alphaViewerToken);
        ResponseEntity<Map<String, Object>> viewerResp =
                controller.createSnapshot(
                        viewerPost, "idem-viewer", validPassingRequest("commit-v"));
        assertEquals(403, viewerResp.getStatusCode().value());
        assertEquals("FORBIDDEN_ROLE", viewerResp.getBody().get("code"));

        // 3. Tenant isolation: Alpha creates snapshot, Beta cannot read it -> 404 (strict tenant
        // scope)
        MockHttpServletRequest alphaPost = authedRequest("POST", alphaEditorToken);
        ResponseEntity<Map<String, Object>> createdResp =
                controller.createSnapshot(
                        alphaPost, "idem-iso-1", validPassingRequest("commit-alpha"));
        assertEquals(201, createdResp.getStatusCode().value());
        CiQualitySnapshotRecord created =
                (CiQualitySnapshotRecord) createdResp.getBody().get("snapshot");

        MockHttpServletRequest betaGet = authedRequest("GET", betaEditorToken);
        ResponseEntity<Map<String, Object>> betaResp =
                controller.getSnapshot(betaGet, created.id());
        assertEquals(404, betaResp.getStatusCode().value());
    }

    @Test
    void validDagTopologicalSortAndPassingBudgetsReturn201WithDeterministicSha256() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-bot", Set.of("OPERATOR"), Duration.ofHours(1));

        // Intentionally supply stages in reverse order to verify Kahn's deterministic topological
        // sort.
        CreateSnapshotRequest req1 =
                new CreateSnapshotRequest(
                        "core-contract-load-suite",
                        "9f8e7d6c5b4a",
                        140L,
                        280L,
                        200L,
                        350L,
                        128,
                        0,
                        0,
                        List.of(
                                new CiStageNode(
                                        "regression-gate", List.of("load-bench", "contract-tests")),
                                new CiStageNode("load-bench", List.of("build-fixtures")),
                                new CiStageNode("contract-tests", List.of("build-fixtures")),
                                new CiStageNode("build-fixtures", List.of())));

        ResponseEntity<Map<String, Object>> resp1 =
                controller.createSnapshot(authedRequest("POST", token), "idem-dag-1", req1);
        assertEquals(201, resp1.getStatusCode().value());
        assertEquals(Boolean.FALSE, resp1.getBody().get("replayed"));
        assertTrue(resp1.getHeaders().getCacheControl().contains("no-store"));

        CiQualitySnapshotRecord snap1 = (CiQualitySnapshotRecord) resp1.getBody().get("snapshot");
        assertEquals(R15CiSuiteModels.GATE_STATUS_PASSED, snap1.gateStatus());
        assertTrue(snap1.violations().isEmpty());
        assertFalse(snap1.circuitBreakerOpen());
        assertEquals(
                List.of("build-fixtures", "contract-tests", "load-bench", "regression-gate"),
                snap1.stageOrder());
        assertEquals(64, snap1.fixtureSha256().length());

        // Same logical DAG in a different input order must yield the exact same deterministic
        // SHA-256.
        CreateSnapshotRequest req2 =
                new CreateSnapshotRequest(
                        "core-contract-load-suite",
                        "9f8e7d6c5b4a",
                        140L,
                        280L,
                        200L,
                        350L,
                        128,
                        0,
                        0,
                        List.of(
                                new CiStageNode("build-fixtures", List.of()),
                                new CiStageNode("contract-tests", List.of("build-fixtures")),
                                new CiStageNode("load-bench", List.of("build-fixtures")),
                                new CiStageNode(
                                        "regression-gate",
                                        List.of("contract-tests", "load-bench"))));

        ResponseEntity<Map<String, Object>> resp2 =
                controller.createSnapshot(authedRequest("POST", token), "idem-dag-2", req2);
        assertEquals(201, resp2.getStatusCode().value());
        CiQualitySnapshotRecord snap2 = (CiQualitySnapshotRecord) resp2.getBody().get("snapshot");
        assertEquals(snap1.fixtureSha256(), snap2.fixtureSha256());
        assertEquals(snap1.stageOrder(), snap2.stageOrder());
    }

    @Test
    void cyclicStageDependencyDagRejectedWith400() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-bot", Set.of("OPERATOR"), Duration.ofHours(1));

        CreateSnapshotRequest cyclicReq =
                new CreateSnapshotRequest(
                        "cyclic-suite",
                        "deadbeef1",
                        100L,
                        200L,
                        250L,
                        400L,
                        50,
                        0,
                        0,
                        List.of(
                                new CiStageNode("stage-a", List.of("stage-c")),
                                new CiStageNode("stage-b", List.of("stage-a")),
                                new CiStageNode("stage-c", List.of("stage-b"))));

        ResponseEntity<Map<String, Object>> cyclicResp =
                controller.createSnapshot(authedRequest("POST", token), "idem-cycle-1", cyclicReq);
        assertEquals(400, cyclicResp.getStatusCode().value());
        assertEquals("INVALID_REQUEST", cyclicResp.getBody().get("code"));
        assertTrue(cyclicResp.getBody().get("message").toString().toLowerCase().contains("cyclic"));

        CreateSnapshotRequest unknownDepReq =
                new CreateSnapshotRequest(
                        "unknown-dep-suite",
                        "deadbeef2",
                        100L,
                        200L,
                        250L,
                        400L,
                        50,
                        0,
                        0,
                        List.of(new CiStageNode("stage-a", List.of("non-existent-stage"))));

        ResponseEntity<Map<String, Object>> unknownResp =
                controller.createSnapshot(
                        authedRequest("POST", token), "idem-unknown-1", unknownDepReq);
        assertEquals(400, unknownResp.getStatusCode().value());
        assertEquals("INVALID_REQUEST", unknownResp.getBody().get("code"));
    }

    @Test
    void latencyRegressionAndFailedTestsMarkFailedRegressionAndTripCircuitBreaker() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-bot", Set.of("OPERATOR"), Duration.ofHours(1));

        // Trigger 5 consecutive regressions within 30s to verify FAILED_REGRESSION & circuit
        // breaker open.
        CiQualitySnapshotRecord lastSnapshot = null;
        for (int i = 1; i <= 5; i++) {
            CreateSnapshotRequest regReq =
                    new CreateSnapshotRequest(
                            "load-regression-suite",
                            "commit-reg-" + i,
                            275L, // exceeds p95BudgetMs 200
                            410L, // exceeds p99BudgetMs 350
                            200L,
                            350L,
                            95,
                            2, // failedTests > 0
                            0,
                            List.of(
                                    new CiStageNode("setup", List.of()),
                                    new CiStageNode("load", List.of("setup"))));

            ResponseEntity<Map<String, Object>> resp =
                    controller.createSnapshot(
                            authedRequest("POST", token), "idem-reg-" + i, regReq);
            assertEquals(201, resp.getStatusCode().value());
            lastSnapshot = (CiQualitySnapshotRecord) resp.getBody().get("snapshot");
            assertEquals(R15CiSuiteModels.GATE_STATUS_FAILED_REGRESSION, lastSnapshot.gateStatus());
            assertEquals(3, lastSnapshot.violations().size());
            if (i < 5) {
                assertFalse(lastSnapshot.circuitBreakerOpen());
            } else {
                assertTrue(lastSnapshot.circuitBreakerOpen());
            }
        }
        assertNotNull(lastSnapshot);
        assertTrue(service.isCircuitBreakerOpen(TENANT_ALPHA));
    }

    @Test
    void idempotencyReplayReturns200AndDivergentPayloadReturns409() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-bot", Set.of("EDITOR"), Duration.ofHours(1));
        CreateSnapshotRequest original = validPassingRequest("sha-idem-1");

        ResponseEntity<Map<String, Object>> first =
                controller.createSnapshot(authedRequest("POST", token), "idem-key-42", original);
        assertEquals(201, first.getStatusCode().value());
        CiQualitySnapshotRecord firstSnap =
                (CiQualitySnapshotRecord) first.getBody().get("snapshot");

        // Exact replay -> 200 with identical snapshot id and replayed=true
        ResponseEntity<Map<String, Object>> replay =
                controller.createSnapshot(authedRequest("POST", token), "idem-key-42", original);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(Boolean.TRUE, replay.getBody().get("replayed"));
        CiQualitySnapshotRecord replaySnap =
                (CiQualitySnapshotRecord) replay.getBody().get("snapshot");
        assertEquals(firstSnap.id(), replaySnap.id());

        // Divergent payload with same Idempotency-Key -> 409 IDEMPOTENCY_CONFLICT
        CreateSnapshotRequest divergent = validPassingRequest("sha-idem-different");
        ResponseEntity<Map<String, Object>> conflict =
                controller.createSnapshot(authedRequest("POST", token), "idem-key-42", divergent);
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.getBody().get("code"));
    }

    @Test
    void optimisticLockingPatchWithStaleVersionReturns409AndValidVersionSucceeds() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-bot", Set.of("EDITOR"), Duration.ofHours(1));
        ResponseEntity<Map<String, Object>> createdResp =
                controller.createSnapshot(
                        authedRequest("POST", token), "idem-opt-1", validPassingRequest("sha-v1"));
        assertEquals(201, createdResp.getStatusCode().value());
        CiQualitySnapshotRecord created =
                (CiQualitySnapshotRecord) createdResp.getBody().get("snapshot");
        assertEquals(1L, created.version());

        // Valid PATCH with expectedVersion=1 -> bumps version to 2
        UpdateSnapshotRequest validPatch =
                new UpdateSnapshotRequest(1L, "sha-v2", 185L, 310L, null, null, 130, 0, 0, null);
        ResponseEntity<Map<String, Object>> patchResp =
                controller.updateSnapshot(authedRequest("PATCH", token), created.id(), validPatch);
        assertEquals(200, patchResp.getStatusCode().value());
        CiQualitySnapshotRecord updated =
                (CiQualitySnapshotRecord) patchResp.getBody().get("snapshot");
        assertEquals(2L, updated.version());
        assertEquals("sha-v2", updated.commitSha());
        assertEquals(185L, updated.p95LatencyMs());

        // Stale PATCH still passing expectedVersion=1 -> 409 VERSION_CONFLICT
        UpdateSnapshotRequest stalePatch =
                new UpdateSnapshotRequest(
                        1L, "sha-stale", 190L, 320L, null, null, null, null, null, null);
        ResponseEntity<Map<String, Object>> staleResp =
                controller.updateSnapshot(authedRequest("PATCH", token), created.id(), stalePatch);
        assertEquals(409, staleResp.getStatusCode().value());
        assertEquals("VERSION_CONFLICT", staleResp.getBody().get("code"));
    }

    @Test
    void cascadingDeleteReturns404AfterDeleteWhilePreservingImmutableUsageLedger() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-admin", Set.of("ADMIN"), Duration.ofHours(1));

        ResponseEntity<Map<String, Object>> createdResp =
                controller.createSnapshot(
                        authedRequest("POST", token), "idem-del-1", validPassingRequest("sha-del"));
        assertEquals(201, createdResp.getStatusCode().value());
        CiQualitySnapshotRecord created =
                (CiQualitySnapshotRecord) createdResp.getBody().get("snapshot");
        assertTrue(repository.countStageEdgesInMemory(created.id()) > 0);

        ResponseEntity<Map<String, Object>> delResp =
                controller.deleteSnapshot(authedRequest("DELETE", token), created.id());
        assertEquals(200, delResp.getStatusCode().value());
        assertEquals(Boolean.TRUE, delResp.getBody().get("deleted"));
        assertEquals(0, repository.countStageEdgesInMemory(created.id()));

        // Subsequent GET returns 404 (no resurrection)
        ResponseEntity<Map<String, Object>> getAfterDelete =
                controller.getSnapshot(authedRequest("GET", token), created.id());
        assertEquals(404, getAfterDelete.getStatusCode().value());

        // Immutable usage ledger still records CREATE_SNAPSHOT, DELETE_SNAPSHOT, and
        // GET_SNAPSHOT_NOT_FOUND
        ResponseEntity<Map<String, Object>> usageResp =
                controller.listUsage(authedRequest("GET", token));
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usageList =
                (List<UsageLedgerRecord>) usageResp.getBody().get("usage");
        assertTrue(usageList.size() >= 3);
        assertTrue(usageList.stream().anyMatch(u -> "CREATE_SNAPSHOT".equals(u.operation())));
        assertTrue(usageList.stream().anyMatch(u -> "DELETE_SNAPSHOT".equals(u.operation())));
        assertTrue(
                usageList.stream().anyMatch(u -> "GET_SNAPSHOT_NOT_FOUND".equals(u.operation())));
    }

    @Test
    void rateLimiterEnforces429AndSseStreamReturnsEmitter() {
        R15CiSuiteService tightRateService =
                new R15CiSuiteService(repository, objectMapper, fixedClock, 2, 0.01);
        R15CiSuiteController tightController =
                new R15CiSuiteController(authGuard, tightRateService);
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_ALPHA, "ci-stream", Set.of("OPERATOR"), Duration.ofHours(1));

        // 1st call: SSE stream returns SseEmitter with Cache-Control: no-store
        ResponseEntity<Object> streamResp =
                tightController.streamEvents(authedRequest("GET", token));
        assertEquals(200, streamResp.getStatusCode().value());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());
        assertTrue(streamResp.getHeaders().getCacheControl().contains("no-store"));

        // 2nd call: listSnapshots succeeds (consumes 2nd and final token)
        ResponseEntity<Map<String, Object>> secondResp =
                tightController.listSnapshots(authedRequest("GET", token));
        assertEquals(200, secondResp.getStatusCode().value());

        // 3rd call: exceeds bucket capacity -> 429 RATE_LIMIT_EXCEEDED with Retry-After header
        ResponseEntity<Map<String, Object>> thirdResp =
                tightController.listSnapshots(authedRequest("GET", token));
        assertEquals(429, thirdResp.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", thirdResp.getBody().get("code"));
        assertNotNull(thirdResp.getHeaders().getFirst("Retry-After"));
    }

    private MockHttpServletRequest authedRequest(String method, String bearerToken) {
        MockHttpServletRequest req =
                new MockHttpServletRequest(
                        method,
                        "/api/v2/rj_stirling_pdf/automated-contract-load-regression-ci-suite");
        req.addHeader("Authorization", "Bearer " + bearerToken);
        req.addHeader("X-Correlation-Id", "corr-test-f15");
        return req;
    }

    private CreateSnapshotRequest validPassingRequest(String commitSha) {
        return new CreateSnapshotRequest(
                "stirling-ci-suite",
                commitSha,
                120L,
                240L,
                200L,
                350L,
                64,
                0,
                0,
                List.of(
                        new CiStageNode("compile", List.of()),
                        new CiStageNode("contract", List.of("compile")),
                        new CiStageNode("load", List.of("contract"))));
    }
}
