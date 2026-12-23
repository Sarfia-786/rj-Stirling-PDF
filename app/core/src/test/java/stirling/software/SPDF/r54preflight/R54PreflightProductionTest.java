package stirling.software.SPDF.r54preflight;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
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
import stirling.software.SPDF.r54preflight.R54PreflightModels.CreatePreflightRequest;
import stirling.software.SPDF.r54preflight.R54PreflightModels.EvaluatePreflightRequest;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightRecord;
import stirling.software.SPDF.r54preflight.R54PreflightModels.UpdatePreflightRequest;

import tools.jackson.databind.ObjectMapper;

class R54PreflightProductionTest {

    private static final String TEST_SECRET =
            "r54-preflight-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R54PreflightRepository repository;
    private R54PreflightService service;
    private R54PreflightController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r54pref_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R54PreflightRepository(ds);
        service =
                new R54PreflightService(
                        repository, objectMapper, TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        controller = new R54PreflightController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/print-preflight");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listPreflights(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createPreflight(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createPreflight(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        PreflightRecord created = (PreflightRecord) createdResp.getBody();
        assertNotNull(created);
        assertTrue(service.verifyPreflightHmac(created));

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPreflight(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createPreflight(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-pf-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createPreflight(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-pf-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreatePreflightRequest mutated =
                new CreatePreflightRequest(null, "Other Booklet", "NUP_2X2", 5, "SRGB", 200);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createPreflight(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-pf-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsBadBleedAndDpi() {
        CreatePreflightRequest badBleed =
                new CreatePreflightRequest(
                        null, "Bad Bleed", "BOOKLET_SADDLE", 50, "CMYK_PDFX4", 300);
        assertTrue(
                controller
                        .createPreflight(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bb",
                                badBleed)
                        .getStatusCode()
                        .is4xxClientError());

        CreatePreflightRequest badDpi =
                new CreatePreflightRequest(null, "Bad DPI", "BOOKLET_SADDLE", 3, "CMYK_PDFX4", 72);
        assertTrue(
                controller
                        .createPreflight(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bd",
                                badDpi)
                        .getStatusCode()
                        .is4xxClientError());
    }

    @Test
    void optimisticLockingPatchEvaluateUsageAndDeleteLifecycle() {
        PreflightRecord created =
                (PreflightRecord)
                        controller
                                .createPreflight(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updatePreflight(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdatePreflightRequest(
                                "Annual Report Booklet v2",
                                "BOOKLET_SADDLE",
                                5,
                                "CMYK_PDFX4",
                                350,
                                "READY",
                                1L));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        PreflightRecord v2 = (PreflightRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updatePreflight(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdatePreflightRequest(
                                        "Stale", null, null, null, null, null, 1L))
                        .getStatusCode());

        assertEquals(
                HttpStatus.OK,
                controller
                        .evaluatePreflight(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new EvaluatePreflightRequest("idem-eval-1", 400, true, true, true))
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
                        .deletePreflight(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPreflight(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void sseAndDualRoutesVerified() {
        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R54PreflightController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/booklet-n-up-crop-print-preflight"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/print-preflight"));
    }

    private CreatePreflightRequest validReq() {
        return new CreatePreflightRequest(
                null, "Annual Report Booklet", "BOOKLET_SADDLE", 3, "CMYK_PDFX4", 300);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/print-preflight");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_54__create_rj_stirling_pdf_print_preflights_f54.sql";
        String sql;
        try (InputStream is = R54PreflightProductionTest.class.getResourceAsStream(path)) {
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
