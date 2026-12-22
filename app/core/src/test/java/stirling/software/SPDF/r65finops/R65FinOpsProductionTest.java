package stirling.software.SPDF.r65finops;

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
import stirling.software.SPDF.r65finops.R65FinOpsModels.CreateFinOpsMeterRequest;
import stirling.software.SPDF.r65finops.R65FinOpsModels.FinOpsMeterRecord;
import stirling.software.SPDF.r65finops.R65FinOpsModels.UpdateFinOpsMeterRequest;
import stirling.software.SPDF.r65finops.R65FinOpsModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R65FinOpsProductionTest {

    private static final String TEST_SECRET =
            "r65-finops-telemetry-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R65FinOpsRepository repository;
    private R65FinOpsService service;
    private R65FinOpsController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r65fin_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R65FinOpsRepository(ds);
        service =
                new R65FinOpsService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R65FinOpsController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/finops-telemetry");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listMeters(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createMeter(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createMeter(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        FinOpsMeterRecord created = (FinOpsMeterRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getMeter(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createMeter(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-fin-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        FinOpsMeterRecord rec = (FinOpsMeterRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.telemetryHmac().length());

        ResponseEntity<?> r2 =
                controller.createMeter(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-fin-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateFinOpsMeterRequest mutated =
                new CreateFinOpsMeterRequest(
                        null, "Other Budget", "CC-999", "API_CALLS", 999999L, 90, "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createMeter(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-fin-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidDimensionAndAlertPct() {
        CreateFinOpsMeterRequest badDim =
                new CreateFinOpsMeterRequest(
                        null, "Bad Dim", "CC-100", "GPU_MINUTES", 1000L, 80, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createMeter(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bd",
                                badDim)
                        .getStatusCode());

        CreateFinOpsMeterRequest badAlert =
                new CreateFinOpsMeterRequest(
                        null, "Bad Alert", "CC-100", "PAGES_PROCESSED", 1000L, 5, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createMeter(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ba",
                                badAlert)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        FinOpsMeterRecord created =
                (FinOpsMeterRecord)
                        controller
                                .createMeter(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateMeter(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateFinOpsMeterRequest(
                                1L, "Q4 Legal Pages", 750000L, 90, "THROTTLED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        FinOpsMeterRecord v2 = (FinOpsMeterRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("THROTTLED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateMeter(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateFinOpsMeterRequest(1L, "Stale", null, null, null))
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
                        .deleteMeter(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getMeter(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R65FinOpsService tightSvc =
                new R65FinOpsService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R65FinOpsController tightCtrl = new R65FinOpsController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listMeters(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listMeters(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listMeters(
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
                        .listMeters(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R65FinOpsController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r07-usage-metering-finops-telemetry"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/finops-telemetry"));
    }

    private CreateFinOpsMeterRequest validReq() {
        return new CreateFinOpsMeterRequest(
                null,
                "Q4 Legal Processing",
                "CC-LEGAL-01",
                "PAGES_PROCESSED",
                500000L,
                80,
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/finops-telemetry");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_65__create_rj_stirling_pdf_finops_meters_f65.sql";
        String sql;
        try (InputStream is = R65FinOpsProductionTest.class.getResourceAsStream(path)) {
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
