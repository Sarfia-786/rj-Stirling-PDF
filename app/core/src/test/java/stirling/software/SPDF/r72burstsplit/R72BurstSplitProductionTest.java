package stirling.software.SPDF.r72burstsplit;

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
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.BurstSplitRuleRecord;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.CreateBurstSplitRuleRequest;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.UpdateBurstSplitRuleRequest;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R72BurstSplitProductionTest {

    private static final String TEST_SECRET =
            "r72-burst-split-production-test-hmac-secret-32-chars-min";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R72BurstSplitRepository repository;
    private R72BurstSplitService service;
    private R72BurstSplitController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r72bst_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R72BurstSplitRepository(ds);
        service =
                new R72BurstSplitService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R72BurstSplitController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authRbacAndTenantIsolationEnforced() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/burst-splitter");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listRules(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createRule(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createRule(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        BurstSplitRuleRecord created = (BurstSplitRuleRecord) createdResp.getBody();
        assertNotNull(created);
        assertEquals(64, created.splitHmac().length());

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getRule(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createRule(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-bst-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createRule(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-bst-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateBurstSplitRuleRequest mutated =
                new CreateBurstSplitRuleRequest(
                        null,
                        "Different Check Batch Rule",
                        "CHECK_BATCH",
                        "MICR_LINE",
                        10,
                        false,
                        "DRAFT");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createRule(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bst-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidDocumentClassTriggerAndMaxPages() {
        CreateBurstSplitRuleRequest badClass =
                new CreateBurstSplitRuleRequest(
                        null, "Bad Class", "PAYROLL", "BARCODE_QR", 25, true, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createRule(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bc",
                                badClass)
                        .getStatusCode());

        CreateBurstSplitRuleRequest badTrigger =
                new CreateBurstSplitRuleRequest(
                        null, "Bad Trigger", "INVOICE", "MAGIC_AI", 25, true, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createRule(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bt",
                                badTrigger)
                        .getStatusCode());

        CreateBurstSplitRuleRequest badPages =
                new CreateBurstSplitRuleRequest(
                        null, "Too Many Pages", "INVOICE", "BARCODE_QR", 501, true, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createRule(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bp",
                                badPages)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        BurstSplitRuleRecord created =
                (BurstSplitRuleRecord)
                        controller
                                .createRule(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateRule(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateBurstSplitRuleRequest(
                                1L,
                                "AP Check Batch MICR v2",
                                "CHECK_BATCH",
                                "MICR_LINE",
                                5,
                                true,
                                "COMPLETED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        BurstSplitRuleRecord v2 = (BurstSplitRuleRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("CHECK_BATCH", v2.documentClass());
        assertEquals("MICR_LINE", v2.splitTrigger());
        assertEquals("COMPLETED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateRule(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateBurstSplitRuleRequest(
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
                        .deleteRule(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getRule(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R72BurstSplitService tightSvc =
                new R72BurstSplitService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R72BurstSplitController tightCtrl = new R72BurstSplitController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listRules(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listRules(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listRules(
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
                        .listRules(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R72BurstSplitController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(
                paths.contains("/api/v2/rj_stirling_pdf/automated-invoice-check-burst-splitter"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/burst-splitter"));
    }

    private CreateBurstSplitRuleRequest validReq() {
        return new CreateBurstSplitRuleRequest(
                null, "AP Invoice QR Splitter", "INVOICE", "BARCODE_QR", 20, true, "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/burst-splitter");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_72__create_rj_stirling_pdf_burst_splits_f72.sql";
        String sql;
        try (InputStream is = R72BurstSplitProductionTest.class.getResourceAsStream(path)) {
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
