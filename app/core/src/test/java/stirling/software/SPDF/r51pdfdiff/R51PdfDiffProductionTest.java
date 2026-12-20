package stirling.software.SPDF.r51pdfdiff;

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
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.CreatePdfDiffRequest;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.PdfDiffRecord;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UpdatePdfDiffRequest;
import stirling.software.SPDF.r51pdfdiff.R51PdfDiffModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R51PdfDiffProductionTest {

    private static final String TEST_SECRET =
            "r51-pdf-diff-production-test-hmac-secret-at-least-32-chars";
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R51PdfDiffRepository repository;
    private R51PdfDiffService service;
    private R51PdfDiffController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r51diff_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R51PdfDiffRepository(ds);
        service =
                new R51PdfDiffService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R51PdfDiffController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/pdf-diff");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listDiffJobs(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createDiffJob(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createDiffJob(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        PdfDiffRecord created = (PdfDiffRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getDiffJob(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createDiffJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-dif-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        PdfDiffRecord rec = (PdfDiffRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.diffReportHmac().length());

        ResponseEntity<?> r2 =
                controller.createDiffJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-dif-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreatePdfDiffRequest mutated =
                new CreatePdfDiffRequest(null, SHA_A, SHA_B, "PIXEL_ONLY", 300, 2, "CHANGED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createDiffJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-dif-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidShaDpiAndTolerance() {
        CreatePdfDiffRequest badSha =
                new CreatePdfDiffRequest(null, "short", SHA_B, "PIXEL_ONLY", 150, 1, null);
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createDiffJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bs",
                                badSha)
                        .getStatusCode());

        CreatePdfDiffRequest badTol =
                new CreatePdfDiffRequest(null, SHA_A, SHA_B, "PIXEL_ONLY", 150, 50, null);
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createDiffJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bt",
                                badTol)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        PdfDiffRecord created =
                (PdfDiffRecord)
                        controller
                                .createDiffJob(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateDiffJob(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdatePdfDiffRequest(1L, "STRUCTURAL_DOM", 300, 3, "CHANGED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        PdfDiffRecord v2 = (PdfDiffRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateDiffJob(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdatePdfDiffRequest(1L, null, null, null, "CLEAN"))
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
                        .deleteDiffJob(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getDiffJob(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R51PdfDiffService tightSvc =
                new R51PdfDiffService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R51PdfDiffController tightCtrl = new R51PdfDiffController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listDiffJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listDiffJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listDiffJobs(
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
                        .listDiffJobs(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R51PdfDiffController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/pixel-structural-pdf-diff-comparator"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/pdf-diff"));
    }

    private CreatePdfDiffRequest validReq() {
        return new CreatePdfDiffRequest(
                null, SHA_A, SHA_B, "HYBRID_PIXEL_STRUCTURAL", 200, 1, "DIFFED");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/pdf-diff");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_51__create_rj_stirling_pdf_diff_jobs_f51.sql";
        String sql;
        try (InputStream is = R51PdfDiffProductionTest.class.getResourceAsStream(path)) {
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
