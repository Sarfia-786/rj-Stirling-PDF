package stirling.software.SPDF.r74extdock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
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
import stirling.software.SPDF.r74extdock.R74ExtDockModels.CreateExtDockRequest;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.ExtDockRecord;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.UpdateExtDockRequest;
import stirling.software.SPDF.r74extdock.R74ExtDockModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R74ExtDockProductionTest {

    private static final String TEST_SECRET =
            "r74-ext-dock-production-test-hmac-secret-minimum-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R74ExtDockRepository repository;
    private R74ExtDockService service;
    private R74ExtDockController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r74ext_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R74ExtDockRepository(ds);
        service =
                new R74ExtDockService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R74ExtDockController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authRbacTenantIsolationAndHmacVerification() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/extension-quick-dock");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listDocks(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createDock(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createDock(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        ExtDockRecord created = (ExtDockRecord) createdResp.getBody();
        assertNotNull(created);
        assertEquals(64, created.dockHmac().length());
        assertTrue(service.verifyDockHmac(created));

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getDock(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createDock(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-dock-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createDock(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-dock-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateExtDockRequest mutated =
                new CreateExtDockRequest(
                        null, "Edge GPO Dock", "EDGE_MV3", "MERGE_TABS", 25, false, "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createDock(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-dock-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidBrowserTargetActionAndTabBatch() {
        CreateExtDockRequest badBrowser =
                new CreateExtDockRequest(
                        null, "Bad Browser", "LEGACY_NPAPI", "PRINT_TO_PDF", 10, true, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createDock(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bb",
                                badBrowser)
                        .getStatusCode());

        CreateExtDockRequest badAction =
                new CreateExtDockRequest(
                        null, "Bad Action", "CHROME_MV3", "EXECUTE_SCRIPT", 10, true, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createDock(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ba",
                                badAction)
                        .getStatusCode());

        CreateExtDockRequest badBatch =
                new CreateExtDockRequest(
                        null, "Too Many Tabs", "ENTERPRISE_GPO", "OCR_CAPTURE", 99, true, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createDock(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bt",
                                badBatch)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        ExtDockRecord created =
                (ExtDockRecord)
                        controller
                                .createDock(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateDock(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateExtDockRequest(
                                1L,
                                "Enterprise Quick Dock v2",
                                "ENTERPRISE_GPO",
                                "REDACT_CLIP",
                                20,
                                true,
                                "ACTIVE"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        ExtDockRecord v2 = (ExtDockRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("ENTERPRISE_GPO", v2.browserTarget());
        assertEquals("REDACT_CLIP", v2.defaultAction());
        assertEquals("ACTIVE", v2.status());
        assertTrue(service.verifyDockHmac(v2));

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateDock(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateExtDockRequest(1L, "Stale", null, null, null, null, null))
                        .getStatusCode());

        UsageSummaryResponse usage =
                (UsageSummaryResponse)
                        controller
                                .getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), 10)
                                .getBody();
        assertNotNull(usage);
        assertEquals(2L, usage.totalOperations());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteDock(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getDock(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R74ExtDockService tightSvc =
                new R74ExtDockService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R74ExtDockController tightCtrl = new R74ExtDockController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listDocks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listDocks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listDocks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordCircuitFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listDocks(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R74ExtDockController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/chrome-edge-extension-quick-pdf-dock"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/extension-quick-dock"));
    }

    private CreateExtDockRequest validReq() {
        return new CreateExtDockRequest(
                null, "Chrome Quick-PDF Dock", "CHROME_MV3", "PRINT_TO_PDF", 10, true, "DRAFT");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/extension-quick-dock");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_74__create_rj_stirling_pdf_ext_docks_f74.sql";
        String sql;
        try (InputStream is = R74ExtDockProductionTest.class.getResourceAsStream(path)) {
            assertNotNull(is, "Migration not found: " + path);
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                cleaned.append(line).append('\n');
            }
        }
        try (Statement st = conn.createStatement()) {
            for (String stmt : cleaned.toString().split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }
}
