package stirling.software.SPDF.r50compress;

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
import stirling.software.SPDF.r50compress.R50CompressModels.CompressionJobRecord;
import stirling.software.SPDF.r50compress.R50CompressModels.CreateCompressionJobRequest;
import stirling.software.SPDF.r50compress.R50CompressModels.UpdateCompressionJobRequest;

import tools.jackson.databind.ObjectMapper;

class R50CompressProductionTest {

    private static final String TEST_SECRET =
            "r50-compress-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R50CompressRepository repository;
    private R50CompressService service;
    private R50CompressController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r50comp_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R50CompressRepository(ds);
        service =
                new R50CompressService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R50CompressController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/deep-compression");
        assertEquals(
                HttpStatus.UNAUTHORIZED, controller.listJobs(unauth, null, null).getStatusCode());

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
        CompressionJobRecord created = (CompressionJobRecord) createdResp.getBody();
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
                        "idem-cp-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-cp-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateCompressionJobRequest mutated =
                new CreateCompressionJobRequest(
                        "other.pdf", "JPEG2K_HIGH_RATIO", 150, 70, false, 1024L, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-cp-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidDpiAndQuality() {
        CreateCompressionJobRequest badDpi =
                new CreateCompressionJobRequest(
                        "scan.pdf", "MRC_JBIG2_LOSSLESS", 40, 85, true, 50000L, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bdpi",
                                badDpi)
                        .getStatusCode());

        CreateCompressionJobRequest badQual =
                new CreateCompressionJobRequest(
                        "scan.pdf", "MRC_JBIG2_LOSSLESS", 300, 5, true, 50000L, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bq",
                                badQual)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        CompressionJobRecord created =
                (CompressionJobRecord)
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
                        new UpdateCompressionJobRequest(
                                "scan-compressed.pdf", null, 300, 90, true, null, "COMPRESSED", 1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        CompressionJobRecord v2 = (CompressionJobRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateJob(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateCompressionJobRequest(
                                        "Stale", null, null, null, null, null, null, 1))
                        .getStatusCode());

        assertEquals(
                HttpStatus.OK,
                controller
                        .getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), null, 10)
                        .getStatusCode());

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
        R50CompressService tightSvc =
                new R50CompressService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R50CompressController tightCtrl = new R50CompressController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listJobs(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listJobs(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R50CompressController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/deep-compression-mrc-jbig2-jpeg2k"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/deep-compression"));
    }

    private CreateCompressionJobRequest validReq() {
        return new CreateCompressionJobRequest(
                "scanned-deed.pdf", "MRC_JBIG2_LOSSLESS", 300, 85, true, 12_500_000L, null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/deep-compression");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_50__create_rj_stirling_pdf_deep_compression_jobs_f50.sql";
        String sql;
        try (InputStream is = R50CompressProductionTest.class.getResourceAsStream(path)) {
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
