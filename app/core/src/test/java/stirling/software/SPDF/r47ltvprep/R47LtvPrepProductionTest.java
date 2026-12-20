package stirling.software.SPDF.r47ltvprep;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.CreateLtvPrepJobRequest;
import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.LtvPrepJobRecord;
import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.UpdateLtvPrepJobRequest;
import stirling.software.SPDF.r47ltvprep.R47LtvPrepModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R47LtvPrepProductionTest {

    private static final String TEST_SECRET =
            "r47-ltv-prep-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R47LtvPrepRepository repository;
    private R47LtvPrepService service;
    private R47LtvPrepController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r47ltv_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R47LtvPrepRepository(ds);
        service =
                new R47LtvPrepService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R47LtvPrepController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void unauthenticatedAndViewerWriteRejected() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/ltv-prep");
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
    }

    @Test
    void tenantIsolationEnforcedOnReadAndDelete() {
        ResponseEntity<?> createdResp =
                controller.createJob(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        LtvPrepJobRecord created = (LtvPrepJobRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getJob(authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .deleteJob(
                                authed("DELETE", "tenant-b", "admin-b", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ltv-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        LtvPrepJobRecord rec = (LtvPrepJobRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.prepDigestHmac().length());
        assertEquals(64, rec.payloadSha256().length());

        ResponseEntity<?> r2 =
                controller.createJob(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ltv-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateLtvPrepJobRequest mutated =
                new CreateLtvPrepJobRequest(
                        null,
                        "master-services-agreement.pdf",
                        6,
                        "B_LTA",
                        "RFC3161_SHA512",
                        true,
                        "PREPARED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ltv-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsOutOfRangeSignatureFieldCount() {
        CreateLtvPrepJobRequest tooLow =
                new CreateLtvPrepJobRequest(
                        null, "doc.pdf", 0, "B_LT", "RFC3161_SHA256", true, "READY");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-low",
                                tooLow)
                        .getStatusCode());

        CreateLtvPrepJobRequest tooHigh =
                new CreateLtvPrepJobRequest(
                        null, "doc.pdf", 51, "B_LT", "RFC3161_SHA256", true, "READY");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-high",
                                tooHigh)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidPadesLevelTsaProfileAndStatus() {
        CreateLtvPrepJobRequest badPades =
                new CreateLtvPrepJobRequest(
                        null, "doc.pdf", 2, "B_INVALID", "RFC3161_SHA256", true, "READY");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bp",
                                badPades)
                        .getStatusCode());

        CreateLtvPrepJobRequest badTsa =
                new CreateLtvPrepJobRequest(
                        null, "doc.pdf", 2, "B_LT", "RFC3161_LEGACY", true, "READY");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bt",
                                badTsa)
                        .getStatusCode());

        CreateLtvPrepJobRequest badStatus =
                new CreateLtvPrepJobRequest(
                        null, "doc.pdf", 2, "B_LT", "RFC3161_SHA256", true, "ARCHIVED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createJob(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bs",
                                badStatus)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchIncrementsVersionAndRejectsStale() {
        LtvPrepJobRecord created =
                (LtvPrepJobRecord)
                        controller
                                .createJob(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-opt",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateJob(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateLtvPrepJobRequest(
                                1L, null, 5, "B_LTA", "RFC3161_SHA384", true, "PREPARED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        LtvPrepJobRecord v2 = (LtvPrepJobRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals(5, v2.signatureFieldCount());
        assertEquals("B_LTA", v2.padesLevel());
        assertEquals("PREPARED", v2.status());
        assertNotEquals(created.payloadSha256(), v2.payloadSha256());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateJob(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateLtvPrepJobRequest(
                                        1L, null, null, null, null, null, "LOCKED"))
                        .getStatusCode());
    }

    @Test
    void usageLedgerAggregatesOperationsAndDeleteCascades() {
        LtvPrepJobRecord created =
                (LtvPrepJobRecord)
                        controller
                                .createJob(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-usg",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        controller.updateJob(
                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                created.id(),
                new UpdateLtvPrepJobRequest(1L, null, 4, null, null, null, "LOCKED"));

        UsageSummaryResponse usage =
                (UsageSummaryResponse)
                        controller
                                .getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), 10)
                                .getBody();
        assertNotNull(usage);
        assertEquals(2L, usage.totalOperations());
        assertEquals(7L, usage.totalSignatureFields());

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
    void rateLimiterReturns429WhenBucketExhausted() {
        R47LtvPrepService tightSvc =
                new R47LtvPrepService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R47LtvPrepController tightCtrl = new R47LtvPrepController(tightSvc, authGuard);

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
    }

    @Test
    void circuitBreakerOpensAfterFiveFailuresPerTenant() {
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
        // Other tenant remains unaffected
        assertEquals(
                HttpStatus.OK,
                controller
                        .listJobs(
                                authed("GET", "tenant-healthy", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
    }

    @Test
    void sseEventStreamAndDualRoutesConfigured() {
        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R47LtvPrepController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r33-pre-sign-acroform-ltv-prep"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/ltv-prep"));
    }

    private CreateLtvPrepJobRequest validReq() {
        return new CreateLtvPrepJobRequest(
                null, "master-services-agreement.pdf", 3, "B_LT", "RFC3161_SHA256", true, "READY");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/ltv-prep");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_47__create_rj_stirling_pdf_ltv_prep_jobs_f47.sql";
        String sql;
        try (InputStream is = R47LtvPrepProductionTest.class.getResourceAsStream(path)) {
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
