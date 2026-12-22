package stirling.software.SPDF.r38webapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r38webapp.R38WebAppModels.ApiErrorException;
import stirling.software.SPDF.r38webapp.R38WebAppModels.CloudEventEnvelope;
import stirling.software.SPDF.r38webapp.R38WebAppModels.CreateWebAppRequest;
import stirling.software.SPDF.r38webapp.R38WebAppModels.UpdateWebAppRequest;
import stirling.software.SPDF.r38webapp.R38WebAppModels.UsageSummaryResponse;
import stirling.software.SPDF.r38webapp.R38WebAppModels.WebAppRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production integration tests for R43-F38 (Standalone Web Application) backed by a real embedded
 * H2 2.4.240 database executing {@code V43_38__create_rj_stirling_pdf_web_apps_f38.sql}.
 */
class R38WebAppProductionTest {

    private static final String TEST_SECRET =
            "r38-production-test-hmac-sha256-secret-key-minimum-32-bytes";
    private static final String MIGRATION_PATH =
            "src/main/resources/db/migration/V43_38__create_rj_stirling_pdf_web_apps_f38.sql";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private JdbcDataSource dataSource;
    private Connection keepAliveConnection;
    private R38WebAppRepository repository;
    private R38WebAppService service;
    private R38WebAppController controller;

    private String tenantAToken;
    private String tenantBToken;
    private String viewerToken;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);

        String dbUrl =
                "jdbc:h2:mem:r38web_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1";
        dataSource = new JdbcDataSource();
        dataSource.setURL(dbUrl);
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        executeMigration(keepAliveConnection);

        repository = new R38WebAppRepository(dataSource, objectMapper);
        service =
                new R38WebAppService(
                        repository,
                        objectMapper,
                        Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC),
                        60,
                        10.0,
                        5,
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(30));
        controller = new R38WebAppController(service, authGuard);

        tenantAToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        tenantBToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "admin-b", Set.of("ADMIN"), Duration.ofHours(1));
        viewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void test01_authEnforcementReturns401And403() {
        MockHttpServletRequest unauth = new MockHttpServletRequest();
        ResponseEntity<?> missingRes = controller.listWebApps(unauth, null, null, null);
        assertEquals(HttpStatus.UNAUTHORIZED, missingRes.getStatusCode());
        assertEquals("no-store", missingRes.getHeaders().getCacheControl());

        MockHttpServletRequest badToken = new MockHttpServletRequest();
        badToken.addHeader("Authorization", "Bearer invalid.token.sig");
        ResponseEntity<?> badRes = controller.listWebApps(badToken, null, null, null);
        assertEquals(HttpStatus.UNAUTHORIZED, badRes.getStatusCode());

        MockHttpServletRequest viewerWrite = requestWithAuth(viewerToken, "tenant-a");
        ResponseEntity<?> forbiddenRes =
                controller.createWebApp(viewerWrite, "idem-viewer-1", validCreateRequest("portal"));
        assertEquals(HttpStatus.FORBIDDEN, forbiddenRes.getStatusCode());
        assertEquals("no-store", forbiddenRes.getHeaders().getCacheControl());
    }

    @Test
    void test02_crossTenantIsolationReturns403And404() {
        MockHttpServletRequest createReq = requestWithAuth(tenantAToken, "tenant-a");
        ResponseEntity<?> createdRes =
                controller.createWebApp(createReq, "idem-iso-1", validCreateRequest("iso-app"));
        assertEquals(HttpStatus.CREATED, createdRes.getStatusCode());
        WebAppRecord created = (WebAppRecord) createdRes.getBody();
        assertNotNull(created);

        MockHttpServletRequest spoofedHeader = requestWithAuth(tenantAToken, "tenant-b");
        ResponseEntity<?> mismatchRes = controller.getWebApp(spoofedHeader, created.id());
        assertEquals(HttpStatus.FORBIDDEN, mismatchRes.getStatusCode());

        MockHttpServletRequest tenantBRead = requestWithAuth(tenantBToken, "tenant-b");
        ResponseEntity<?> crossReadRes = controller.getWebApp(tenantBRead, created.id());
        assertEquals(HttpStatus.NOT_FOUND, crossReadRes.getStatusCode());

        MockHttpServletRequest tenantBDelete = requestWithAuth(tenantBToken, "tenant-b");
        ResponseEntity<?> crossDeleteRes = controller.deleteWebApp(tenantBDelete, created.id());
        assertEquals(HttpStatus.NOT_FOUND, crossDeleteRes.getStatusCode());
    }

    @Test
    void test03_createPersistsSha256CspDigest() {
        String csp = "default-src 'self'; script-src 'self'; frame-ancestors 'none'";
        CreateWebAppRequest req =
                new CreateWebAppRequest(
                        "docs-portal",
                        "https://pdf.example.com",
                        "1.2.3",
                        "DARK",
                        csp,
                        List.of("merge", "split", "ocr"),
                        "ACTIVE");

        ResponseEntity<?> response =
                controller.createWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"), "idem-create", req);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals("\"1\"", response.getHeaders().getETag());

        WebAppRecord record = (WebAppRecord) response.getBody();
        assertNotNull(record);
        assertEquals(R38WebAppService.sha256Hex(csp), record.cspPolicySha256());
        assertEquals("DARK", record.themeMode());
        assertEquals("ACTIVE", record.status());
        assertEquals(1L, record.version());
    }

    @Test
    void test04_idempotentReplayReturns200AndMismatchReturns409() {
        CreateWebAppRequest req = validCreateRequest("replay-app");
        ResponseEntity<?> first =
                controller.createWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"), "idem-same-key", req);
        assertEquals(HttpStatus.CREATED, first.getStatusCode());
        WebAppRecord firstRecord = (WebAppRecord) first.getBody();

        ResponseEntity<?> replay =
                controller.createWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"), "idem-same-key", req);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotency-Replayed"));
        WebAppRecord replayRecord = (WebAppRecord) replay.getBody();
        assertNotNull(firstRecord);
        assertNotNull(replayRecord);
        assertEquals(firstRecord.id(), replayRecord.id());

        CreateWebAppRequest mutated =
                new CreateWebAppRequest(
                        "replay-app",
                        "https://other.example.com",
                        "1.0.0",
                        "LIGHT",
                        "default-src 'self'",
                        List.of("merge"),
                        "ACTIVE");
        ResponseEntity<?> conflict =
                controller.createWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"), "idem-same-key", mutated);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    void test05_validationRejectsInsecureOriginBadSemVerAndInvalidTheme() {
        CreateWebAppRequest httpOrigin =
                new CreateWebAppRequest(
                        "bad-origin-1",
                        "http://insecure.example.com",
                        "1.0.0",
                        "LIGHT",
                        null,
                        null,
                        null);
        assertEquals(
                422,
                controller
                        .createWebApp(
                                requestWithAuth(tenantAToken, "tenant-a"), "idem-bad-1", httpOrigin)
                        .getStatusCode()
                        .value());

        CreateWebAppRequest jsOrigin =
                new CreateWebAppRequest(
                        "bad-origin-2", "javascript:alert(1)", "1.0.0", "LIGHT", null, null, null);
        assertEquals(
                422,
                controller
                        .createWebApp(
                                requestWithAuth(tenantAToken, "tenant-a"), "idem-bad-2", jsOrigin)
                        .getStatusCode()
                        .value());

        CreateWebAppRequest blankOrigin =
                new CreateWebAppRequest("bad-origin-3", "   ", "1.0.0", "LIGHT", null, null, null);
        assertEquals(
                400,
                controller
                        .createWebApp(
                                requestWithAuth(tenantAToken, "tenant-a"),
                                "idem-bad-3",
                                blankOrigin)
                        .getStatusCode()
                        .value());

        CreateWebAppRequest badSemver =
                new CreateWebAppRequest(
                        "bad-ver", "https://safe.example.com", "v1.0", "LIGHT", null, null, null);
        assertEquals(
                422,
                controller
                        .createWebApp(
                                requestWithAuth(tenantAToken, "tenant-a"), "idem-bad-4", badSemver)
                        .getStatusCode()
                        .value());

        CreateWebAppRequest badTheme =
                new CreateWebAppRequest(
                        "bad-theme", "https://safe.example.com", "1.0.0", "NEON", null, null, null);
        assertEquals(
                422,
                controller
                        .createWebApp(
                                requestWithAuth(tenantAToken, "tenant-a"), "idem-bad-5", badTheme)
                        .getStatusCode()
                        .value());
    }

    @Test
    void test06_optimisticLockingPatchReturns200AndStaleReturns409() {
        ResponseEntity<?> createdRes =
                controller.createWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"),
                        "idem-patch",
                        validCreateRequest("patch-app"));
        WebAppRecord created = (WebAppRecord) createdRes.getBody();
        assertNotNull(created);

        UpdateWebAppRequest update =
                new UpdateWebAppRequest(
                        "https://app-v2.example.com",
                        "2.0.0",
                        "LIGHT",
                        "default-src 'self'; img-src https:",
                        List.of("merge", "compress"),
                        "MAINTENANCE",
                        null);

        ResponseEntity<?> patchOk =
                controller.updateWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"), created.id(), "\"1\"", update);
        assertEquals(HttpStatus.OK, patchOk.getStatusCode());
        assertEquals("\"2\"", patchOk.getHeaders().getETag());
        WebAppRecord updated = (WebAppRecord) patchOk.getBody();
        assertNotNull(updated);
        assertEquals(2L, updated.version());
        assertEquals("2.0.0", updated.bundleVersion());
        assertEquals("MAINTENANCE", updated.status());

        ResponseEntity<?> stale =
                controller.updateWebApp(
                        requestWithAuth(tenantAToken, "tenant-a"), created.id(), "\"1\"", update);
        assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void test07_listGetDeleteLifecycleWithoutResurrection() {
        WebAppRecord created =
                (WebAppRecord)
                        controller
                                .createWebApp(
                                        requestWithAuth(tenantAToken, "tenant-a"),
                                        "idem-lifecycle",
                                        validCreateRequest("lifecycle-app"))
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> listRes =
                controller.listWebApps(requestWithAuth(tenantAToken, "tenant-a"), "ACTIVE", 10, 0);
        assertEquals(HttpStatus.OK, listRes.getStatusCode());
        Map<String, Object> listBody = (Map<String, Object>) listRes.getBody();
        assertNotNull(listBody);
        assertEquals(1, listBody.get("count"));

        ResponseEntity<?> deleteRes =
                controller.deleteWebApp(requestWithAuth(tenantAToken, "tenant-a"), created.id());
        assertEquals(HttpStatus.NO_CONTENT, deleteRes.getStatusCode());
        assertEquals("no-store", deleteRes.getHeaders().getCacheControl());

        ResponseEntity<?> getAfterDelete =
                controller.getWebApp(requestWithAuth(tenantAToken, "tenant-a"), created.id());
        assertEquals(HttpStatus.NOT_FOUND, getAfterDelete.getStatusCode());

        ResponseEntity<?> listAfterDelete =
                controller.listWebApps(requestWithAuth(tenantAToken, "tenant-a"), null, 10, 0);
        Map<String, Object> listAfterBody = (Map<String, Object>) listAfterDelete.getBody();
        assertNotNull(listAfterBody);
        assertEquals(0, listAfterBody.get("count"));
    }

    @Test
    void test08_immutableUsageLedgerTracksOperations() {
        controller.createWebApp(
                requestWithAuth(tenantAToken, "tenant-a"),
                "idem-usage-1",
                validCreateRequest("usage-app"));
        controller.listWebApps(requestWithAuth(tenantAToken, "tenant-a"), null, 10, 0);

        ResponseEntity<?> usageRes =
                controller.getUsage(requestWithAuth(tenantAToken, "tenant-a"), 20);
        assertEquals(HttpStatus.OK, usageRes.getStatusCode());
        assertEquals("no-store", usageRes.getHeaders().getCacheControl());
        UsageSummaryResponse summary = (UsageSummaryResponse) usageRes.getBody();
        assertNotNull(summary);
        assertEquals("tenant-a", summary.tenantId());
        assertTrue(summary.totalOperations() >= 2L);
        assertEquals(1L, summary.countsByOperation().get("CREATE"));
        assertEquals(1L, summary.countsByOperation().get("LIST"));
    }

    @Test
    void test09_rateLimiterReturns429AndCircuitBreakerReturns503() {
        R38WebAppService tightRateService =
                new R38WebAppService(
                        repository,
                        objectMapper,
                        Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC),
                        2,
                        0.01,
                        5,
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(30));
        R38WebAppController tightController = new R38WebAppController(tightRateService, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightController
                        .listWebApps(requestWithAuth(tenantAToken, "tenant-a"), null, 10, 0)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightController
                        .listWebApps(requestWithAuth(tenantAToken, "tenant-a"), null, 10, 0)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightController
                        .listWebApps(requestWithAuth(tenantAToken, "tenant-a"), null, 10, 0)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordDownstreamFailure("tenant-a");
        }
        ResponseEntity<?> openRes =
                controller.listWebApps(requestWithAuth(tenantAToken, "tenant-a"), null, 10, 0);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, openRes.getStatusCode());

        assertThrows(
                ApiErrorException.class,
                () ->
                        service.listWebApps(
                                authGuard.requireRead(
                                        requestWithAuth(tenantAToken, "tenant-a"), "tenant-a"),
                                null,
                                10,
                                0));
    }

    @Test
    void test10_cloudEventsEnvelopeSseAndDualRouteMapping() {
        RequestMapping mapping = R38WebAppController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/standalone-web-application"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/web-app"));

        CloudEventEnvelope env =
                service.buildCloudEvent(
                        R38WebAppService.EVENT_CREATED, "webapp_1", Map.of("status", "ACTIVE"));
        assertEquals("1.0", env.specversion());
        assertEquals(R38WebAppService.EVENT_SOURCE, env.source());
        assertEquals(R38WebAppService.EVENT_CREATED, env.type());
        assertEquals("application/json", env.datacontenttype());

        SseEmitter emitter = controller.streamEvents(requestWithAuth(tenantAToken, "tenant-a"));
        assertNotNull(emitter);
    }

    private static MockHttpServletRequest requestWithAuth(String token, String tenantHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        if (tenantHeader != null) {
            req.addHeader("X-Tenant-Id", tenantHeader);
        }
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static CreateWebAppRequest validCreateRequest(String slug) {
        return new CreateWebAppRequest(
                slug,
                "https://app.example.com",
                "1.0.0",
                "SYSTEM",
                "default-src 'self'",
                List.of("merge", "split"),
                "ACTIVE");
    }

    private static void executeMigration(Connection connection) throws IOException, SQLException {
        Path path = Path.of(MIGRATION_PATH);
        if (!Files.exists(path)) {
            path = Path.of("app/core").resolve(MIGRATION_PATH);
        }
        String sql = Files.readString(path, StandardCharsets.UTF_8);
        try (Statement stmt = connection.createStatement()) {
            for (String statement : sql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("--")) {
                    stmt.execute(trimmed);
                } else if (trimmed.contains("CREATE ")) {
                    stmt.execute(trimmed);
                }
            }
        }
    }
}
