package stirling.software.SPDF.r40integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import javax.sql.DataSource;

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
import stirling.software.SPDF.r40integration.R40IntegrationModels.CreateIntegrationRequest;
import stirling.software.SPDF.r40integration.R40IntegrationModels.ModuleEdge;
import stirling.software.SPDF.r40integration.R40IntegrationModels.PlatformIntegrationRecord;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UpdateIntegrationRequest;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R40IntegrationProductionTest {

    private static final String TEST_SECRET =
            "r40-integration-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R40IntegrationRepository repository;
    private R40IntegrationService service;
    private R40IntegrationController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        DataSource dataSource =
                new SimpleDriverDataSource(
                        "jdbc:h2:mem:r40int_"
                                + UUID.randomUUID().toString().replace("-", "")
                                + ";DB_CLOSE_DELAY=-1");
        keepAliveConnection = dataSource.getConnection();
        applyMigration(keepAliveConnection);
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R40IntegrationRepository(dataSource, objectMapper);
        service =
                new R40IntegrationService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R40IntegrationController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authAndTenantIsolationEnforced() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/platform-integration");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listManifests(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createManifest(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createManifest(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        PlatformIntegrationRecord created = (PlatformIntegrationRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getManifest(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createManifest(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-int-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        PlatformIntegrationRecord rec1 = (PlatformIntegrationRecord) r1.getBody();
        assertNotNull(rec1);
        assertEquals(64, rec1.attestationHmac().length());
        assertEquals(64, rec1.payloadSha256().length());

        ResponseEntity<?> r2 =
                controller.createManifest(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-int-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateIntegrationRequest mutated =
                new CreateIntegrationRequest(
                        null,
                        "Release v1.0 Global",
                        "GLOBAL",
                        99,
                        List.of("R43-F36", "R43-F40"),
                        List.of(new ModuleEdge("R43-F36", "R43-F40")),
                        "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createManifest(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-int-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void kahnDagCycleDetectionRejectsCyclicModuleDependencies() {
        CreateIntegrationRequest cyclic =
                new CreateIntegrationRequest(
                        null,
                        "Cyclic Release",
                        "CANARY",
                        80,
                        List.of("R43-F36", "R43-F37", "R43-F40"),
                        List.of(
                                new ModuleEdge("R43-F36", "R43-F37"),
                                new ModuleEdge("R43-F37", "R43-F40"),
                                new ModuleEdge("R43-F40", "R43-F36")),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createManifest(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-cyc",
                                cyclic)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidQuorumAndStage() {
        CreateIntegrationRequest badQuorum =
                new CreateIntegrationRequest(
                        null, "Bad Quorum", "STAGED", 20, List.of("R43-F36"), List.of(), "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createManifest(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bq",
                                badQuorum)
                        .getStatusCode());

        CreateIntegrationRequest badStage =
                new CreateIntegrationRequest(
                        null, "Bad Stage", "ALPHA", 80, List.of("R43-F36"), List.of(), "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createManifest(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bs",
                                badStage)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        PlatformIntegrationRecord created =
                (PlatformIntegrationRecord)
                        controller
                                .createManifest(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateManifest(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateIntegrationRequest(
                                1L, "Global GA Manifest", "GLOBAL", 98, null, null, "ACTIVE"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        PlatformIntegrationRecord v2 = (PlatformIntegrationRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("GLOBAL", v2.rolloutStage());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateManifest(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateIntegrationRequest(
                                        1L, "Stale", null, null, null, null, null))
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
                        .deleteManifest(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getManifest(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R40IntegrationService tightSvc =
                new R40IntegrationService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R40IntegrationController tightCtrl = new R40IntegrationController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listManifests(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listManifests(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listManifests(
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
                        .listManifests(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R40IntegrationController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/final-platform-integration"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/platform-integration"));
    }

    private CreateIntegrationRequest validReq() {
        return new CreateIntegrationRequest(
                null,
                "Platform v1.0 GA Rollout",
                "STAGED",
                95,
                List.of("R43-F36", "R43-F37", "R43-F38", "R43-F39", "R43-F40"),
                List.of(
                        new ModuleEdge("R43-F36", "R43-F40"),
                        new ModuleEdge("R43-F37", "R43-F40"),
                        new ModuleEdge("R43-F38", "R43-F40"),
                        new ModuleEdge("R43-F39", "R43-F40")),
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/platform-integration");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_40__create_rj_stirling_pdf_platform_integrations_f40.sql";
        String sql;
        try (InputStream is = R40IntegrationProductionTest.class.getResourceAsStream(path)) {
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

    private static final class SimpleDriverDataSource implements DataSource {
        private final String url;

        private SimpleDriverDataSource(String url) {
            this.url = url;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
