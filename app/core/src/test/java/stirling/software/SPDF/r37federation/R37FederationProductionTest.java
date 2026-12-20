package stirling.software.SPDF.r37federation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r37federation.R37FederationModels.CloudEventEnvelope;
import stirling.software.SPDF.r37federation.R37FederationModels.CreateShareRequest;
import stirling.software.SPDF.r37federation.R37FederationModels.FederatedShareRecord;
import stirling.software.SPDF.r37federation.R37FederationModels.UpdateShareRequest;
import stirling.software.SPDF.r37federation.R37FederationModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R37FederationProductionTest {

    private static final String TEST_SECRET =
            "r37-production-test-hmac-secret-at-least-32-chars-long";
    private static final String MANIFEST_SHA =
            "a3f1b2c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f80";
    private static final String TENANT_A = "tenant-alpha";
    private static final String TENANT_B = "tenant-beta";

    private Connection keepAliveConnection;
    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R37FederationRepository repository;
    private R37FederationService service;
    private R37FederationController controller;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r37fed_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        String ddl = loadMigrationSql();
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : ddl.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R37FederationRepository(dataSource);
        service =
                new R37FederationService(
                        repository,
                        objectMapper,
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        Clock.systemUTC(),
                        60.0,
                        1.0);
        controller = new R37FederationController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void test01_authRejectsMissingAndInsufficientRole() {
        MockHttpServletRequest unauthReq = new MockHttpServletRequest("GET", "/");
        unauthReq.addHeader("X-Tenant-Id", TENANT_A);
        ResponseEntity<?> unauthRes = controller.listShares(unauthReq, null);
        assertEquals(401, unauthRes.getStatusCode().value());
        assertEquals("no-store", unauthRes.getHeaders().getCacheControl());

        String viewerToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "viewer-1", Set.of("VIEWER"), Duration.ofHours(1));
        MockHttpServletRequest writeReq = authedRequest("POST", TENANT_A, viewerToken);
        ResponseEntity<?> forbiddenRes =
                controller.createShare(writeReq, "idem-auth-1", sampleCreate("READ_ONLY", 500));
        assertEquals(403, forbiddenRes.getStatusCode().value());
        assertEquals("no-store", forbiddenRes.getHeaders().getCacheControl());
    }

    @Test
    void test02_crossTenantIsolationEnforced() {
        String tokenA = adminToken(TENANT_A, "admin-a");
        String tokenB = adminToken(TENANT_B, "admin-b");

        ResponseEntity<?> createdRes =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA),
                        "idem-iso-1",
                        sampleCreate("READ_ONLY", 250));
        assertEquals(201, createdRes.getStatusCode().value());
        FederatedShareRecord created = (FederatedShareRecord) createdRes.getBody();
        assertNotNull(created);

        // Tenant B presenting Tenant A header -> 403
        MockHttpServletRequest spoofHeaderReq = authedRequest("GET", TENANT_A, tokenB);
        ResponseEntity<?> spoofRes = controller.getShare(spoofHeaderReq, created.id());
        assertEquals(403, spoofRes.getStatusCode().value());

        // Tenant B presenting own header trying to read Tenant A resource -> 404
        MockHttpServletRequest crossReadReq = authedRequest("GET", TENANT_B, tokenB);
        ResponseEntity<?> crossReadRes = controller.getShare(crossReadReq, created.id());
        assertEquals(404, crossReadRes.getStatusCode().value());
    }

    @Test
    void test03_createPersistsSha256AndVerifiesHmacSeal() {
        String tokenA = adminToken(TENANT_A, "admin-a");
        ResponseEntity<?> res =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA),
                        "idem-seal-1",
                        sampleCreate("DERIVATIVE", 1250));
        assertEquals(201, res.getStatusCode().value());
        assertEquals("no-store", res.getHeaders().getCacheControl());

        FederatedShareRecord share = (FederatedShareRecord) res.getBody();
        assertNotNull(share);
        assertEquals(64, share.payloadSha256().length());
        assertEquals(64, share.shareTokenHmac().length());
        assertTrue(service.verifyShareTokenSeal(share));

        FederatedShareRecord tampered =
                new FederatedShareRecord(
                        share.id(),
                        share.tenantId(),
                        share.idempotencyKey(),
                        share.targetOrgId(),
                        share.datasetSlug(),
                        "FULL_SYNC",
                        share.revenueShareBps(),
                        share.manifestSha256(),
                        share.shareTokenHmac(),
                        share.expiresAt(),
                        share.status(),
                        share.payloadSha256(),
                        share.version(),
                        share.createdBy(),
                        share.createdAt(),
                        share.updatedAt());
        assertFalse(service.verifyShareTokenSeal(tampered));
    }

    @Test
    void test04_idempotentReplayReturns200AndDivergentPayloadReturns409() {
        String tokenA = adminToken(TENANT_A, "admin-a");
        CreateShareRequest req = sampleCreate("READ_ONLY", 300);

        ResponseEntity<?> first =
                controller.createShare(authedRequest("POST", TENANT_A, tokenA), "idem-dup-1", req);
        assertEquals(201, first.getStatusCode().value());
        FederatedShareRecord firstShare = (FederatedShareRecord) first.getBody();

        ResponseEntity<?> replay =
                controller.createShare(authedRequest("POST", TENANT_A, tokenA), "idem-dup-1", req);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotent-Replay"));
        assertEquals(firstShare.id(), ((FederatedShareRecord) replay.getBody()).id());

        ResponseEntity<?> conflict =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA),
                        "idem-dup-1",
                        sampleCreate("FULL_SYNC", 900));
        assertEquals(409, conflict.getStatusCode().value());
    }

    @Test
    void test05_validationRejectsInvalidScopeBpsAndPastExpiry() {
        String tokenA = adminToken(TENANT_A, "admin-a");

        ResponseEntity<?> missingKey =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA),
                        "",
                        sampleCreate("READ_ONLY", 100));
        assertEquals(400, missingKey.getStatusCode().value());

        ResponseEntity<?> badScope =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA),
                        "idem-val-1",
                        sampleCreate("ADMIN_ALL", 100));
        assertEquals(422, badScope.getStatusCode().value());

        ResponseEntity<?> badBps =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA),
                        "idem-val-2",
                        sampleCreate("READ_ONLY", 10001));
        assertEquals(422, badBps.getStatusCode().value());

        CreateShareRequest pastExpiry =
                new CreateShareRequest(
                        "partner-org",
                        "pdf-corpus",
                        "READ_ONLY",
                        100,
                        MANIFEST_SHA,
                        Instant.now().minus(Duration.ofMinutes(10)));
        ResponseEntity<?> badExp =
                controller.createShare(
                        authedRequest("POST", TENANT_A, tokenA), "idem-val-3", pastExpiry);
        assertEquals(422, badExp.getStatusCode().value());
    }

    @Test
    void test06_optimisticLockingPatchSucceedsAndStaleVersionReturns409() {
        String tokenA = adminToken(TENANT_A, "admin-a");
        FederatedShareRecord created =
                (FederatedShareRecord)
                        controller
                                .createShare(
                                        authedRequest("POST", TENANT_A, tokenA),
                                        "idem-opt-1",
                                        sampleCreate("READ_ONLY", 400))
                                .getBody();
        assertNotNull(created);
        assertEquals(1, created.version());

        UpdateShareRequest okUpdate = new UpdateShareRequest(1, "DERIVATIVE", 750, "PAUSED", null);
        ResponseEntity<?> updatedRes =
                controller.updateShare(
                        authedRequest("PATCH", TENANT_A, tokenA), created.id(), okUpdate);
        assertEquals(200, updatedRes.getStatusCode().value());
        FederatedShareRecord updated = (FederatedShareRecord) updatedRes.getBody();
        assertEquals(2, updated.version());
        assertEquals("PAUSED", updated.status());
        assertTrue(service.verifyShareTokenSeal(updated));

        ResponseEntity<?> staleRes =
                controller.updateShare(
                        authedRequest("PATCH", TENANT_A, tokenA), created.id(), okUpdate);
        assertEquals(409, staleRes.getStatusCode().value());
    }

    @Test
    @SuppressWarnings("unchecked")
    void test07_listGetDeleteLifecycleWithoutResurrection() {
        String tokenA = adminToken(TENANT_A, "admin-a");
        FederatedShareRecord created =
                (FederatedShareRecord)
                        controller
                                .createShare(
                                        authedRequest("POST", TENANT_A, tokenA),
                                        "idem-life-1",
                                        sampleCreate("READ_ONLY", 200))
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> listRes =
                controller.listShares(authedRequest("GET", TENANT_A, tokenA), "ACTIVE");
        assertEquals(200, listRes.getStatusCode().value());
        assertEquals(1, ((List<FederatedShareRecord>) listRes.getBody()).size());

        ResponseEntity<?> delRes =
                controller.deleteShare(authedRequest("DELETE", TENANT_A, tokenA), created.id());
        assertEquals(204, delRes.getStatusCode().value());

        ResponseEntity<?> getAfterDel =
                controller.getShare(authedRequest("GET", TENANT_A, tokenA), created.id());
        assertEquals(404, getAfterDel.getStatusCode().value());

        ResponseEntity<?> delAgain =
                controller.deleteShare(authedRequest("DELETE", TENANT_A, tokenA), created.id());
        assertEquals(404, delAgain.getStatusCode().value());
    }

    @Test
    void test08_immutableUsageLedgerTracksLifecycle() {
        String tokenA = adminToken(TENANT_A, "admin-a");
        CreateShareRequest req = sampleCreate("READ_ONLY", 500);
        FederatedShareRecord created =
                (FederatedShareRecord)
                        controller
                                .createShare(
                                        authedRequest("POST", TENANT_A, tokenA), "idem-usg-1", req)
                                .getBody();
        controller.createShare(authedRequest("POST", TENANT_A, tokenA), "idem-usg-1", req);
        controller.updateShare(
                authedRequest("PATCH", TENANT_A, tokenA),
                created.id(),
                new UpdateShareRequest(1, "FULL_SYNC", 600, "ACTIVE", null));
        controller.deleteShare(authedRequest("DELETE", TENANT_A, tokenA), created.id());

        ResponseEntity<?> usageRes = controller.getUsage(authedRequest("GET", TENANT_A, tokenA));
        assertEquals(200, usageRes.getStatusCode().value());
        UsageSummaryResponse summary = (UsageSummaryResponse) usageRes.getBody();
        assertNotNull(summary);
        assertEquals(4, summary.totalEvents());
        assertEquals(1, summary.createCount());
        assertEquals(1, summary.replayCount());
        assertEquals(1, summary.updateCount());
        assertEquals(1, summary.deleteCount());
        assertEquals(2200, summary.totalRevenueShareBps());
    }

    @Test
    void test09_rateLimiter429AndCircuitBreaker503() {
        R37FederationService tightService =
                new R37FederationService(
                        repository,
                        objectMapper,
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        Clock.systemUTC(),
                        2.0,
                        0.0);
        R37FederationController tightController =
                new R37FederationController(tightService, authGuard);
        String tokenA = adminToken(TENANT_A, "admin-a");

        assertEquals(
                200,
                tightController
                        .listShares(authedRequest("GET", TENANT_A, tokenA), null)
                        .getStatusCode()
                        .value());
        assertEquals(
                200,
                tightController
                        .listShares(authedRequest("GET", TENANT_A, tokenA), null)
                        .getStatusCode()
                        .value());
        assertEquals(
                429,
                tightController
                        .listShares(authedRequest("GET", TENANT_A, tokenA), null)
                        .getStatusCode()
                        .value());

        for (int i = 0; i < 5; i++) {
            service.recordFailure(TENANT_B);
        }
        String tokenB = adminToken(TENANT_B, "admin-b");
        ResponseEntity<?> cbRes =
                controller.listShares(authedRequest("GET", TENANT_B, tokenB), null);
        assertEquals(503, cbRes.getStatusCode().value());
    }

    @Test
    void test10_cloudEventEnvelopeSseAndDualRouteMapping() {
        RequestMapping mapping = R37FederationController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> routes = List.of(mapping.value());
        assertTrue(
                routes.contains(
                        "/api/v2/rj_stirling_pdf/cross-org-federated-sharing-data-marketplace"));
        assertTrue(routes.contains("/api/v2/rj_stirling_pdf/federated-sharing"));

        CloudEventEnvelope env =
                service.buildCloudEvent(
                        "stirling.federation.share.created",
                        "fsh_test",
                        Map.of("tenantId", TENANT_A));
        assertEquals("1.0", env.specversion());
        assertEquals("application/json", env.datacontenttype());
        assertEquals(R37FederationService.EVENT_SOURCE, env.source());

        String tokenA = adminToken(TENANT_A, "admin-a");
        ResponseEntity<?> sseRes = controller.streamEvents(authedRequest("GET", TENANT_A, tokenA));
        assertEquals(200, sseRes.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, sseRes.getHeaders().getContentType());
        assertEquals("no-store", sseRes.getHeaders().getCacheControl());
        assertTrue(sseRes.getBody() instanceof SseEmitter);
    }

    private String adminToken(String tenantId, String principalId) {
        return tokenCodec.issueBearerToken(
                tenantId, principalId, Set.of("ADMIN"), Duration.ofHours(1));
    }

    private static MockHttpServletRequest authedRequest(
            String method, String tenantId, String token) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, "/");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        return req;
    }

    private static CreateShareRequest sampleCreate(String scope, int bps) {
        return new CreateShareRequest(
                "partner-org",
                "pdf-marketplace-v1",
                scope,
                bps,
                MANIFEST_SHA,
                Instant.now().plus(Duration.ofDays(30)));
    }

    private static String loadMigrationSql() throws Exception {
        Path direct =
                Path.of(
                        "/tmp/stirling-prod/app/core/src/main/resources/db/migration/"
                                + "V43_37__create_rj_stirling_pdf_federated_shares_f37.sql");
        if (Files.exists(direct)) {
            return Files.readString(direct, StandardCharsets.UTF_8);
        }
        return Files.readString(
                Path.of(
                        "src/main/resources/db/migration/"
                                + "V43_37__create_rj_stirling_pdf_federated_shares_f37.sql"),
                StandardCharsets.UTF_8);
    }
}
