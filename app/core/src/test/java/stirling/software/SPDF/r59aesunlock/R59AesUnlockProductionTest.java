package stirling.software.SPDF.r59aesunlock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import stirling.software.SPDF.r59aesunlock.R59AesUnlockModels.AesPolicyRecord;
import stirling.software.SPDF.r59aesunlock.R59AesUnlockModels.ApiErrorException;
import stirling.software.SPDF.r59aesunlock.R59AesUnlockModels.CreateAesPolicyRequest;
import stirling.software.SPDF.r59aesunlock.R59AesUnlockModels.UpdateAesPolicyRequest;
import stirling.software.SPDF.r59aesunlock.R59AesUnlockModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R59AesUnlockProductionTest {

    private static final String TEST_SECRET =
            "r59-aes-unlock-production-test-master-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R59AesUnlockRepository repository;
    private R59AesUnlockService service;
    private R59AesUnlockController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r59aes_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R59AesUnlockRepository(ds);
        service =
                new R59AesUnlockService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R59AesUnlockController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/aes-policy");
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

        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        AesPolicyRecord created = (AesPolicyRecord) createdResp.getBody();
        assertNotNull(created);

        // Verify real AES-256-GCM unwrap succeeds for tenant-a and fails AAD check for tenant-b
        byte[] dek =
                service.unwrapDataKeyAes256Gcm(
                        "tenant-a", created.id(), created.wrappedKeyEnvelope());
        assertEquals(32, dek.length);
        assertThrows(
                ApiErrorException.class,
                () ->
                        service.unwrapDataKeyAes256Gcm(
                                "tenant-b", created.id(), created.wrappedKeyEnvelope()));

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
                        "idem-aes-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createPolicy(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-aes-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateAesPolicyRequest mutated =
                new CreateAesPolicyRequest(
                        null, "Other Policy", "AES_256_CBC_R6", false, false, false, "LOCKED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-aes-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidCipherSuite() {
        CreateAesPolicyRequest badCipher =
                new CreateAesPolicyRequest(
                        null, "Weak RC4", "RC4_128", true, false, false, "LOCKED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bc",
                                badCipher)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        AesPolicyRecord created =
                (AesPolicyRecord)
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
                        new UpdateAesPolicyRequest(
                                1L, "Board Deck Unlocked", true, true, false, "UNLOCKED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        AesPolicyRecord v2 = (AesPolicyRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("UNLOCKED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updatePolicy(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateAesPolicyRequest(1L, "Stale", null, null, null, null))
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
        R59AesUnlockService tightSvc =
                new R59AesUnlockService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R59AesUnlockController tightCtrl = new R59AesUnlockController(tightSvc, authGuard);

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

        RequestMapping mapping = R59AesUnlockController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/aes-256-encryption-policy-unlocker"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/aes-policy"));
    }

    private CreateAesPolicyRequest validReq() {
        return new CreateAesPolicyRequest(
                null, "Board Deck AES-256-GCM", "AES_256_GCM", true, false, false, "LOCKED");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/aes-policy");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_59__create_rj_stirling_pdf_aes_policies_f59.sql";
        String sql;
        try (InputStream is = R59AesUnlockProductionTest.class.getResourceAsStream(path)) {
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
