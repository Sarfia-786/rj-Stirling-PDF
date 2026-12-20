package stirling.software.SPDF.r71slideweb;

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
import stirling.software.SPDF.r71slideweb.R71SlideWebModels.CreateSlideWebImportRequest;
import stirling.software.SPDF.r71slideweb.R71SlideWebModels.SlideWebImportRecord;
import stirling.software.SPDF.r71slideweb.R71SlideWebModels.UpdateSlideWebImportRequest;
import stirling.software.SPDF.r71slideweb.R71SlideWebModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R71SlideWebProductionTest {

    private static final String TEST_SECRET =
            "r71-slide-web-importer-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R71SlideWebRepository repository;
    private R71SlideWebService service;
    private R71SlideWebController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r71swi_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R71SlideWebRepository(ds);
        service =
                new R71SlideWebService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R71SlideWebController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/slide-web-importer");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listJobs(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createJob(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        SlideWebImportRecord created = (SlideWebImportRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getJob(authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-swi-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-swi-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateSlideWebImportRequest mutated =
                new CreateSlideWebImportRequest(
                        null,
                        "Different Deck",
                        "FIGMA_EXPORT",
                        "https://assets.example.com/other",
                        300,
                        false,
                        "QUEUED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-swi-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationBlocksSsrfLoopbackAndInvalidDpi() {
        CreateSlideWebImportRequest ssrf =
                new CreateSlideWebImportRequest(
                        null,
                        "SSRF Probe",
                        "HTML_URL",
                        "https://169.254.169.254/latest/meta-data",
                        150,
                        true,
                        "QUEUED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ssrf",
                                ssrf)
                        .getStatusCode());

        CreateSlideWebImportRequest badDpi =
                new CreateSlideWebImportRequest(
                        null,
                        "Bad DPI",
                        "GOOGLE_SLIDES",
                        "https://slides.example.com/deck-1",
                        1200,
                        true,
                        "QUEUED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-dpi",
                                badDpi)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        SlideWebImportRecord created =
                (SlideWebImportRecord)
                        controller
                                .createJob(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateJob(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateSlideWebImportRequest(
                                1L, "Q4 Board Deck Final", null, 300, true, "COMPLETED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        SlideWebImportRecord v2 = (SlideWebImportRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("COMPLETED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateJob(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateSlideWebImportRequest(
                                        1L, "Stale", null, null, null, null))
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
                        .deleteJob(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getJob(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R71SlideWebService tightSvc =
                new R71SlideWebService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R71SlideWebController tightCtrl = new R71SlideWebController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listJobs(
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
                        .listJobs(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R71SlideWebController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r30-r05-slide-web-asset-pdf-importer"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/slide-web-importer"));
    }

    private CreateSlideWebImportRequest validReq() {
        return new CreateSlideWebImportRequest(
                null,
                "Q4 Board Deck Import",
                "GOOGLE_SLIDES",
                "https://slides.example.com/presentations/q4-board",
                150,
                true,
                "QUEUED");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/slide-web-importer");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_71__create_rj_stirling_pdf_slide_web_imports_f71.sql";
        String sql;
        try (InputStream is = R71SlideWebProductionTest.class.getResourceAsStream(path)) {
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
