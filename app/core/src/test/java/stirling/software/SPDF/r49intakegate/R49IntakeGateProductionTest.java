package stirling.software.SPDF.r49intakegate;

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
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.CreateGateRequest;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.IntakeGateRecord;
import stirling.software.SPDF.r49intakegate.R49IntakeGateModels.UpdateGateRequest;

import tools.jackson.databind.ObjectMapper;

class R49IntakeGateProductionTest {

    private static final String TEST_SECRET =
            "r49-intake-gate-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R49IntakeGateRepository repository;
    private R49IntakeGateService service;
    private R49IntakeGateController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r49intake_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R49IntakeGateRepository(ds);
        service =
                new R49IntakeGateService(
                        repository,
                        objectMapper,
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        Clock.systemUTC(),
                        60,
                        10.0);
        controller = new R49IntakeGateController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/intake-split-gate");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listGates(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createGate(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createGate(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        IntakeGateRecord created = (IntakeGateRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getGate(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createGate(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ig-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createGate(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ig-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateGateRequest mutated =
                new CreateGateRequest("Other Gate", "S3_DROP", "BLANK_PAGE", 80, 100, false, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createGate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ig-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsBadThresholdAndStrategy() {
        CreateGateRequest badConf =
                new CreateGateRequest(
                        "Bad Conf", "EMAIL_INGEST", "QR_SEPARATOR", 25, 50, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createGate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bc",
                                badConf)
                        .getStatusCode());

        CreateGateRequest badStrat =
                new CreateGateRequest(
                        "Bad Strat", "EMAIL_INGEST", "INVALID_STRAT", 85, 50, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createGate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bs",
                                badStrat)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        IntakeGateRecord created =
                (IntakeGateRecord)
                        controller
                                .createGate(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateGate(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateGateRequest(
                                "Updated Gate", null, null, 95, 250, true, null, "ACTIVE", 1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        IntakeGateRecord v2 = (IntakeGateRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateGate(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateGateRequest(
                                        "Stale", null, null, null, null, null, null, null, 1))
                        .getStatusCode());

        assertEquals(
                HttpStatus.OK,
                controller
                        .getUsage(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id(),
                                10)
                        .getStatusCode());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteGate(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getGate(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R49IntakeGateService tightSvc =
                new R49IntakeGateService(
                        repository,
                        objectMapper,
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        Clock.systemUTC(),
                        2,
                        0.0001);
        R49IntakeGateController tightCtrl = new R49IntakeGateController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listGates(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listGates(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listGates(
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
                        .listGates(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R49IntakeGateController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r01-r34-intake-split-boundary-gate"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/intake-split-gate"));
    }

    private CreateGateRequest validReq() {
        return new CreateGateRequest(
                "Claims Intake Gate", "EMAIL_INGEST", "NEURAL_HEADER", 90, 200, true, null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/intake-split-gate");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_49__create_rj_stirling_pdf_intake_gates_f49.sql";
        String sql;
        try (InputStream is = R49IntakeGateProductionTest.class.getResourceAsStream(path)) {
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
