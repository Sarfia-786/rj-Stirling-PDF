package stirling.software.SPDF.r69ocgcad;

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
import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.CreateOcgLayerRequest;
import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.OcgLayerRecord;
import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.UpdateOcgLayerRequest;
import stirling.software.SPDF.r69ocgcad.R69OcgCadModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R69OcgCadProductionTest {

    private static final String TEST_SECRET =
            "r69-ocg-cad-layer-production-test-hmac-secret-32-chars!!";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R69OcgCadRepository repository;
    private R69OcgCadService service;
    private R69OcgCadController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r69ocg_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R69OcgCadRepository(ds);
        service =
                new R69OcgCadService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R69OcgCadController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/ocg-cad-layer");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listLayers(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createLayer(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createLayer(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        OcgLayerRecord created = (OcgLayerRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getLayer(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createLayer(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ocg-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        OcgLayerRecord rec = (OcgLayerRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.ocgHmac().length());

        ResponseEntity<?> r2 =
                controller.createLayer(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ocg-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateOcgLayerRequest mutated =
                new CreateOcgLayerRequest(
                        null, "Different Floorplan", "SVG_11", 42, false, true, "EXPORTED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createLayer(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ocg-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidFormatAndLayerCount() {
        CreateOcgLayerRequest badFormat =
                new CreateOcgLayerRequest(null, "Bad Format", "DWG_2000", 10, true, false, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createLayer(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bf",
                                badFormat)
                        .getStatusCode());

        CreateOcgLayerRequest badCountLow =
                new CreateOcgLayerRequest(
                        null, "Zero Layers", "DXF_R2018", 0, true, false, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createLayer(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bcl",
                                badCountLow)
                        .getStatusCode());

        CreateOcgLayerRequest badCountHigh =
                new CreateOcgLayerRequest(
                        null, "Too Many Layers", "PDF_OCG_FILTERED", 501, true, false, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createLayer(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bch",
                                badCountHigh)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        OcgLayerRecord created =
                (OcgLayerRecord)
                        controller
                                .createLayer(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateLayer(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateOcgLayerRequest(
                                1L, "Tower B Level 4 Rev2", 36, true, true, "EXPORTED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        OcgLayerRecord v2 = (OcgLayerRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("EXPORTED", v2.status());
        assertEquals(36, v2.layerCount());
        assertTrue(v2.flattenHiddenLayers());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateLayer(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateOcgLayerRequest(1L, "Stale", null, null, null, null))
                        .getStatusCode());

        UsageSummaryResponse usage =
                (UsageSummaryResponse)
                        controller
                                .getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), 10)
                                .getBody();
        assertNotNull(usage);
        assertEquals(2L, usage.totalOperations());
        assertEquals(60L, usage.totalLayersProcessed());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteLayer(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getLayer(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R69OcgCadService tightSvc =
                new R69OcgCadService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R69OcgCadController tightCtrl = new R69OcgCadController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listLayers(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listLayers(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listLayers(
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
                        .listLayers(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R69OcgCadController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/vector-to-cad-layer-ocg-manager"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/ocg-cad-layer"));
    }

    private CreateOcgLayerRequest validReq() {
        return new CreateOcgLayerRequest(
                null, "Tower B Level 4", "DXF_R2018", 24, true, false, "DRAFT");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/ocg-cad-layer");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_69__create_rj_stirling_pdf_ocg_layers_f69.sql";
        String sql;
        try (InputStream is = R69OcgCadProductionTest.class.getResourceAsStream(path)) {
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
