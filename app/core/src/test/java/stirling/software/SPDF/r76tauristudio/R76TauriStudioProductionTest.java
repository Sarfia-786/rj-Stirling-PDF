package stirling.software.SPDF.r76tauristudio;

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
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.CreateTauriStudioRequest;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.TauriStudioRecord;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.UpdateTauriStudioRequest;
import stirling.software.SPDF.r76tauristudio.R76TauriStudioModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R76TauriStudioProductionTest {

    private static final String TEST_SECRET =
            "r76-tauri-desktop-studio-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R76TauriStudioRepository repository;
    private R76TauriStudioService service;
    private R76TauriStudioController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r76tds_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R76TauriStudioRepository(ds);
        service =
                new R76TauriStudioService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R76TauriStudioController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/tauri-desktop-studio");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listProfiles(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createProfile(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createProfile(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        TauriStudioRecord created = (TauriStudioRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getProfile(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createProfile(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-tds-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createProfile(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-tds-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateTauriStudioRequest mutated =
                new CreateTauriStudioRequest(
                        null, "Different Profile", "WINDOWS", "Ctrl+Alt+P", 200, false, "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createProfile(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-tds-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidOsAndBatchCount() {
        CreateTauriStudioRequest badOs =
                new CreateTauriStudioRequest(
                        null, "Bad OS", "FREEBSD", "Ctrl+Shift+P", 50, true, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createProfile(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-os",
                                badOs)
                        .getStatusCode());

        CreateTauriStudioRequest badBatch =
                new CreateTauriStudioRequest(
                        null, "Too Many", "LINUX", "Ctrl+Shift+P", 5000, true, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createProfile(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bb",
                                badBatch)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        TauriStudioRecord created =
                (TauriStudioRecord)
                        controller
                                .createProfile(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateProfile(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateTauriStudioRequest(
                                1L, "Linux Hotkey Studio v2", "Super+Alt+M", 250, true, "ACTIVE"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        TauriStudioRecord v2 = (TauriStudioRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("ACTIVE", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateProfile(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateTauriStudioRequest(1L, "Stale", null, null, null, null))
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
                        .deleteProfile(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getProfile(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R76TauriStudioService tightSvc =
                new R76TauriStudioService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R76TauriStudioController tightCtrl = new R76TauriStudioController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listProfiles(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listProfiles(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listProfiles(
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
                        .listProfiles(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R76TauriStudioController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/tauri-desktop-studio-batch-hotkey"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/tauri-desktop-studio"));
    }

    private CreateTauriStudioRequest validReq() {
        return new CreateTauriStudioRequest(
                null, "Linux Hotkey Studio", "LINUX", "Ctrl+Shift+M", 100, true, "DRAFT");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/tauri-desktop-studio");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_76__create_rj_stirling_pdf_tauri_studios_f76.sql";
        String sql;
        try (InputStream is = R76TauriStudioProductionTest.class.getResourceAsStream(path)) {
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
