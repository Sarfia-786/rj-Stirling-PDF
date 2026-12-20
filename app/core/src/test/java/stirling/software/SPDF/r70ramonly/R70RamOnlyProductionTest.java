package stirling.software.SPDF.r70ramonly;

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
import stirling.software.SPDF.r70ramonly.R70RamOnlyModels.CreateRamSessionRequest;
import stirling.software.SPDF.r70ramonly.R70RamOnlyModels.RamSessionPolicyRecord;
import stirling.software.SPDF.r70ramonly.R70RamOnlyModels.UpdateRamSessionRequest;
import stirling.software.SPDF.r70ramonly.R70RamOnlyModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R70RamOnlyProductionTest {

    private static final String TEST_SECRET =
            "r70-ram-only-ephemeral-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R70RamOnlyRepository repository;
    private R70RamOnlyService service;
    private R70RamOnlyController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r70ram_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R70RamOnlyRepository(ds);
        service =
                new R70RamOnlyService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R70RamOnlyController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authTenantIsolationAndRealBufferZeroization() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/ram-ephemeral");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listPolicies(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        // Verify real ephemeral buffer zeroization
        byte[] secretBuf = "SENSITIVE_PDF_BYTES_IN_RAM".getBytes(StandardCharsets.UTF_8);
        String attestation = service.wipeEphemeralBuffer(secretBuf, "RANDOM_OVERWRITE");
        assertEquals(64, attestation.length());
        for (byte b : secretBuf) {
            assertEquals(0, b);
        }

        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        RamSessionPolicyRecord created = (RamSessionPolicyRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPolicy(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createPolicy(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ram-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createPolicy(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-ram-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateRamSessionRequest mutated =
                new CreateRamSessionRequest(
                        null, "Other RAM Policy", 1024, 600, "ZERO_FILL", false, "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-ram-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidHeapAndWipeAlgorithm() {
        CreateRamSessionRequest badHeap =
                new CreateRamSessionRequest(
                        null, "Too Huge", 65536, 120, "RANDOM_OVERWRITE", true, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bh",
                                badHeap)
                        .getStatusCode());

        CreateRamSessionRequest badWipe =
                new CreateRamSessionRequest(null, "Bad Wipe", 256, 120, "NO_WIPE", true, "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bw",
                                badWipe)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        RamSessionPolicyRecord created =
                (RamSessionPolicyRecord)
                        controller
                                .createPolicy(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updatePolicy(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateRamSessionRequest(
                                1L,
                                "Defense Zero-Disk v2",
                                512,
                                180,
                                "GCM_KEY_DESTROY",
                                true,
                                "WIPED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        RamSessionPolicyRecord v2 = (RamSessionPolicyRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("WIPED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updatePolicy(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateRamSessionRequest(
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
                        .deletePolicy(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPolicy(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R70RamOnlyService tightSvc =
                new R70RamOnlyService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R70RamOnlyController tightCtrl = new R70RamOnlyController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listPolicies(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listPolicies(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listPolicies(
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
                        .listPolicies(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R70RamOnlyController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/ram-only-zero-disk-ephemeral-mode"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/ram-ephemeral"));
    }

    private CreateRamSessionRequest validReq() {
        return new CreateRamSessionRequest(
                null, "Defense Zero-Disk RAM Policy", 256, 300, "RANDOM_OVERWRITE", true, "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/ram-ephemeral");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_70__create_rj_stirling_pdf_ram_sessions_f70.sql";
        String sql;
        try (InputStream is = R70RamOnlyProductionTest.class.getResourceAsStream(path)) {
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
