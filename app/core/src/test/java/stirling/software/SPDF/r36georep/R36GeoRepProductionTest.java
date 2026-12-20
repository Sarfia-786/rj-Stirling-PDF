package stirling.software.SPDF.r36georep;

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
import stirling.software.SPDF.r36georep.R36GeoRepModels.CreateGeoRepRequest;
import stirling.software.SPDF.r36georep.R36GeoRepModels.DagEdge;
import stirling.software.SPDF.r36georep.R36GeoRepModels.GeoReplicationRecord;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UpdateGeoRepRequest;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R36GeoRepProductionTest {

    private static final String TEST_SECRET =
            "r36-georep-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R36GeoRepRepository repository;
    private R36GeoRepService service;
    private R36GeoRepController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        DataSource dataSource =
                new SimpleDriverDataSource(
                        "jdbc:h2:mem:r36georep_"
                                + UUID.randomUUID().toString().replace("-", "")
                                + ";DB_CLOSE_DELAY=-1");
        keepAliveConnection = dataSource.getConnection();
        applyMigration(keepAliveConnection);
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R36GeoRepRepository(dataSource, objectMapper);
        service =
                new R36GeoRepService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R36GeoRepController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/geo-replication");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listTopologies(unauth, null, null, null).getStatusCode());

        MockHttpServletRequest viewerPost =
                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER"));
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller.createTopology(viewerPost, "idem-v", validReq()).getStatusCode());

        MockHttpServletRequest spoof = authed("GET", "tenant-a", "admin-a", Set.of("ADMIN"));
        spoof.removeHeader("X-Tenant-Id");
        spoof.addHeader("X-Tenant-Id", "tenant-b");
        assertEquals(
                HttpStatus.FORBIDDEN,
                controller.listTopologies(spoof, null, null, null).getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createTopology(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        GeoReplicationRecord created = (GeoReplicationRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTopology(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        MockHttpServletRequest req1 = authed("POST", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> r1 = controller.createTopology(req1, "idem-geo-1", validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        GeoReplicationRecord rec1 = (GeoReplicationRecord) r1.getBody();
        assertNotNull(rec1);
        assertEquals(64, rec1.checkpointHmac().length());
        assertEquals(64, rec1.payloadSha256().length());

        ResponseEntity<?> r2 =
                controller.createTopology(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-geo-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateGeoRepRequest mutated =
                new CreateGeoRepRequest(
                        null,
                        "EU-US Active-Active v2",
                        "us-east-1",
                        List.of("eu-central-1", "ap-south-1"),
                        List.of(new DagEdge("us-east-1", "eu-central-1")),
                        "CRDT_MERGE",
                        30,
                        "ACTIVE");
        ResponseEntity<?> r3 =
                controller.createTopology(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-geo-1",
                        mutated);
        assertEquals(HttpStatus.CONFLICT, r3.getStatusCode());
    }

    @Test
    void kahnDagCycleDetectionRejectsCyclesWith400() {
        CreateGeoRepRequest cyclic =
                new CreateGeoRepRequest(
                        null,
                        "Cyclic Topology",
                        "us-east-1",
                        List.of("eu-central-1", "ap-south-1"),
                        List.of(
                                new DagEdge("us-east-1", "eu-central-1"),
                                new DagEdge("eu-central-1", "ap-south-1"),
                                new DagEdge("ap-south-1", "us-east-1")),
                        "LWW",
                        15,
                        "ACTIVE");
        ResponseEntity<?> resp =
                controller.createTopology(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-cycle-1",
                        cyclic);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
    }

    @Test
    void validationRejectsInvalidConflictModeAndRpo() {
        CreateGeoRepRequest badRpo =
                new CreateGeoRepRequest(
                        null,
                        "Bad RPO",
                        "us-east-1",
                        List.of("eu-central-1"),
                        List.of(),
                        "LWW",
                        9999,
                        "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createTopology(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bad-rpo",
                                badRpo)
                        .getStatusCode());

        CreateGeoRepRequest badMode =
                new CreateGeoRepRequest(
                        null,
                        "Bad Mode",
                        "us-east-1",
                        List.of("eu-central-1"),
                        List.of(),
                        "RANDOM",
                        15,
                        "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createTopology(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bad-mode",
                                badMode)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchAndDeleteLifecycle() {
        GeoReplicationRecord created =
                (GeoReplicationRecord)
                        controller
                                .createTopology(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life-1",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateTopology(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateGeoRepRequest(
                                1L, "Updated Topology", null, null, "CRDT_MERGE", 10, "PAUSED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        GeoReplicationRecord v2 = (GeoReplicationRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("PAUSED", v2.status());

        ResponseEntity<?> stale =
                controller.updateTopology(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateGeoRepRequest(1L, "Stale", null, null, null, null, null));
        assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());

        ResponseEntity<?> usageResp =
                controller.getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), 10);
        assertEquals(HttpStatus.OK, usageResp.getStatusCode());
        UsageSummaryResponse usage = (UsageSummaryResponse) usageResp.getBody();
        assertNotNull(usage);
        assertEquals(2L, usage.totalOperations());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteTopology(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTopology(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R36GeoRepService tightSvc =
                new R36GeoRepService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R36GeoRepController tightCtrl = new R36GeoRepController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTopologies(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTopologies(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listTopologies(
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
                        .listTopologies(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R36GeoRepController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(
                paths.contains(
                        "/api/v2/rj_stirling_pdf/active-active-multi-region-geo-replication"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/geo-replication"));
    }

    private CreateGeoRepRequest validReq() {
        return new CreateGeoRepRequest(
                null,
                "US-EU Active-Active",
                "us-east-1",
                List.of("eu-central-1", "ap-south-1"),
                List.of(
                        new DagEdge("us-east-1", "eu-central-1"),
                        new DagEdge("eu-central-1", "ap-south-1")),
                "LWW",
                15,
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/geo-replication");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_36__create_rj_stirling_pdf_geo_replications_f36.sql";
        String sql;
        try (InputStream is = R36GeoRepProductionTest.class.getResourceAsStream(path)) {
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
