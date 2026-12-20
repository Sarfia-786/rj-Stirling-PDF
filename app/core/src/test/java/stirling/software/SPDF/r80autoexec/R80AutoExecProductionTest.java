package stirling.software.SPDF.r80autoexec;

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
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.AutoNlPlanRecord;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.CreateAutoNlPlanRequest;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.UpdateAutoNlPlanRequest;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R80AutoExecProductionTest {

    private static final String TEST_SECRET =
            "r80-auto-nl-execution-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R80AutoExecRepository repository;
    private R80AutoExecService service;
    private R80AutoExecController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r80nlx_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R80AutoExecRepository(ds, objectMapper);
        service =
                new R80AutoExecService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R80AutoExecController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/auto-nl-execution");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listPlans(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createPlan(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createPlan(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        AutoNlPlanRecord created = (AutoNlPlanRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPlan(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void kahnDagValidationRejectsCyclesAndUnknownNodes() {
        CreateAutoNlPlanRequest cyclic =
                new CreateAutoNlPlanRequest(
                        null,
                        "Cyclic Plan",
                        "OCR then redact then OCR",
                        "DRY_RUN",
                        List.of("ocr", "redact", "export"),
                        List.of(
                                List.of("ocr", "redact"),
                                List.of("redact", "export"),
                                List.of("export", "ocr")),
                        true,
                        "DRAFT");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPlan(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-cyc",
                                cyclic)
                        .getStatusCode());

        CreateAutoNlPlanRequest unknown =
                new CreateAutoNlPlanRequest(
                        null,
                        "Unknown Node",
                        "Broken edge",
                        "DRY_RUN",
                        List.of("ocr", "export"),
                        List.of(List.of("ocr", "ghost")),
                        true,
                        "DRAFT");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPlan(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-unk",
                                unknown)
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createPlan(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-nlx-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createPlan(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-nlx-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateAutoNlPlanRequest mutated =
                new CreateAutoNlPlanRequest(
                        null,
                        "Other Plan",
                        "Compress only",
                        "SUPERVISED",
                        List.of("compress"),
                        List.of(),
                        true,
                        "VALIDATED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createPlan(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-nlx-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        AutoNlPlanRecord created =
                (AutoNlPlanRecord)
                        controller
                                .createPlan(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updatePlan(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateAutoNlPlanRequest(
                                1L, "Intake Pipeline Executed", null, true, "EXECUTED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        AutoNlPlanRecord v2 = (AutoNlPlanRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("EXECUTED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updatePlan(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateAutoNlPlanRequest(1L, "Stale", null, null, null))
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
                        .deletePlan(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPlan(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R80AutoExecService tightSvc =
                new R80AutoExecService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R80AutoExecController tightCtrl = new R80AutoExecController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listPlans(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listPlans(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listPlans(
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
                        .listPlans(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R80AutoExecController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(
                paths.contains("/api/v2/rj_stirling_pdf/autonomous-natural-language-ai-execution"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/auto-nl-execution"));
    }

    private CreateAutoNlPlanRequest validReq() {
        return new CreateAutoNlPlanRequest(
                null,
                "Intake OCR & Redact Pipeline",
                "Run OCR, redact SSNs, and export PDF/A-2b",
                "SUPERVISED",
                List.of("ocr", "redact", "export"),
                List.of(List.of("ocr", "redact"), List.of("redact", "export")),
                true,
                "VALIDATED");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/auto-nl-execution");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_80__create_rj_stirling_pdf_auto_nl_plans_f80.sql";
        String sql;
        try (InputStream is = R80AutoExecProductionTest.class.getResourceAsStream(path)) {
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
