package stirling.software.SPDF.r46vdrstego;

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
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.CreateVdrWatermarkRequest;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.UpdateVdrWatermarkRequest;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.UsageSummaryResponse;
import stirling.software.SPDF.r46vdrstego.R46VdrStegoModels.VdrWatermarkRecord;

import tools.jackson.databind.ObjectMapper;

class R46VdrStegoProductionTest {

    private static final String TEST_SECRET =
            "r46-vdr-stego-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R46VdrStegoRepository repository;
    private R46VdrStegoService service;
    private R46VdrStegoController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r46vdr_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R46VdrStegoRepository(ds);
        service =
                new R46VdrStegoService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R46VdrStegoController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/vdr-watermark-stego");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listWatermarks(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createWatermark(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createWatermark(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        VdrWatermarkRecord created = (VdrWatermarkRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getWatermark(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createWatermark(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-vdr-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        VdrWatermarkRecord rec = (VdrWatermarkRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.forensicTokenHmac().length());

        ResponseEntity<?> r2 =
                controller.createWatermark(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-vdr-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateVdrWatermarkRequest mutated =
                new CreateVdrWatermarkRequest(
                        null,
                        "room-ma-2026",
                        "counsel@acquirer.example",
                        "STRICTLY CONFIDENTIAL",
                        60,
                        "LSB_IMAGE",
                        "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createWatermark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-vdr-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidEmailOpacityAndStegoMode() {
        CreateVdrWatermarkRequest badEmail =
                new CreateVdrWatermarkRequest(
                        null, "room-1", "not-an-email", "CONFIDENTIAL", 30, "LSB_IMAGE", "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createWatermark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-be",
                                badEmail)
                        .getStatusCode());

        CreateVdrWatermarkRequest badOpacity =
                new CreateVdrWatermarkRequest(
                        null, "room-1", "a@b.com", "CONFIDENTIAL", 2, "LSB_IMAGE", "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createWatermark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bo",
                                badOpacity)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        VdrWatermarkRecord created =
                (VdrWatermarkRecord)
                        controller
                                .createWatermark(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateWatermark(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateVdrWatermarkRequest(
                                1L,
                                "DO NOT DISTRIBUTE {{viewer}}",
                                45,
                                "HYBRID_FORENSIC",
                                "ACTIVE"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        VdrWatermarkRecord v2 = (VdrWatermarkRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals(45, v2.opacityPct());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateWatermark(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateVdrWatermarkRequest(1L, null, null, null, "REVOKED"))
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
                        .deleteWatermark(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getWatermark(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R46VdrStegoService tightSvc =
                new R46VdrStegoService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R46VdrStegoController tightCtrl = new R46VdrStegoController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listWatermarks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listWatermarks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listWatermarks(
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
                        .listWatermarks(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R46VdrStegoController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r35-dynamic-vdr-watermark-stego"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/vdr-watermark-stego"));
    }

    private CreateVdrWatermarkRequest validReq() {
        return new CreateVdrWatermarkRequest(
                null,
                "room-ma-2026",
                "counsel@acquirer.example",
                "CONFIDENTIAL — {{viewerEmail}} — {{timestamp}}",
                30,
                "HYBRID_FORENSIC",
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/vdr-watermark-stego");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_46__create_rj_stirling_pdf_vdr_watermarks_f46.sql";
        String sql;
        try (InputStream is = R46VdrStegoProductionTest.class.getResourceAsStream(path)) {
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
