package stirling.software.SPDF.r45verapdf;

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
import stirling.software.SPDF.r45verapdf.R45VeraPdfModels.CreateCertificationRequest;
import stirling.software.SPDF.r45verapdf.R45VeraPdfModels.UpdateCertificationRequest;
import stirling.software.SPDF.r45verapdf.R45VeraPdfModels.UsageSummaryResponse;
import stirling.software.SPDF.r45verapdf.R45VeraPdfModels.VeraPdfCertificationRecord;

import tools.jackson.databind.ObjectMapper;

class R45VeraPdfProductionTest {

    private static final String TEST_SECRET =
            "r45-verapdf-production-test-hmac-secret-at-least-32-chars";
    private static final String VALID_XMP_SHA = "b".repeat(64);

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R45VeraPdfRepository repository;
    private R45VeraPdfService service;
    private R45VeraPdfController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r45vera_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R45VeraPdfRepository(ds);
        service =
                new R45VeraPdfService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R45VeraPdfController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/verapdf-pdfa");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listCertifications(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createCertification(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createCertification(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        VeraPdfCertificationRecord created = (VeraPdfCertificationRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getCertification(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createCertification(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-vp-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        VeraPdfCertificationRecord rec = (VeraPdfCertificationRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.certificationHmac().length());

        ResponseEntity<?> r2 =
                controller.createCertification(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-vp-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateCertificationRequest mutated =
                new CreateCertificationRequest(
                        null,
                        "archive-2026.pdf",
                        "PDFA_4",
                        "CMYK_FOGRA39",
                        true,
                        VALID_XMP_SHA,
                        "CERTIFIED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createCertification(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-vp-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidProfileIccAndXmpSha() {
        CreateCertificationRequest badProf =
                new CreateCertificationRequest(
                        null, "doc.pdf", "PDFA_99", "SRGB_V4", true, VALID_XMP_SHA, "CERTIFIED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createCertification(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bp",
                                badProf)
                        .getStatusCode());

        CreateCertificationRequest badSha =
                new CreateCertificationRequest(
                        null, "doc.pdf", "PDFA_3B", "SRGB_V4", true, "short", "CERTIFIED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createCertification(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bs",
                                badSha)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        VeraPdfCertificationRecord created =
                (VeraPdfCertificationRecord)
                        controller
                                .createCertification(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateCertification(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateCertificationRequest(
                                1L, null, "PDFA_4", "CMYK_FOGRA39", true, "CERTIFIED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        VeraPdfCertificationRecord v2 = (VeraPdfCertificationRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("PDFA_4", v2.pdfaProfile());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateCertification(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateCertificationRequest(
                                        1L, null, null, null, null, "REVOKED"))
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
                        .deleteCertification(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getCertification(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R45VeraPdfService tightSvc =
                new R45VeraPdfService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R45VeraPdfController tightCtrl = new R45VeraPdfController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listCertifications(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listCertifications(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listCertifications(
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
                        .listCertifications(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R45VeraPdfController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/verapdf-certified-pdf-a-1-2b-3b-4"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/verapdf-pdfa"));
    }

    private CreateCertificationRequest validReq() {
        return new CreateCertificationRequest(
                null,
                "annual-filing-2026.pdf",
                "PDFA_3B",
                "SRGB_V4",
                true,
                VALID_XMP_SHA,
                "CERTIFIED");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/verapdf-pdfa");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_45__create_rj_stirling_pdf_verapdf_certifications_f45.sql";
        String sql;
        try (InputStream is = R45VeraPdfProductionTest.class.getResourceAsStream(path)) {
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
