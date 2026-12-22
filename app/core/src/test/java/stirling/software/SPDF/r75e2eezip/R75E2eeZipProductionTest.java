package stirling.software.SPDF.r75e2eezip;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.ApiErrorException;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.CreateE2eeArchiveRequest;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.E2eeArchiveRecord;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UpdateE2eeArchiveRequest;
import stirling.software.SPDF.r75e2eezip.R75E2eeZipModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R75E2eeZipProductionTest {

    private static final String TEST_SECRET =
            "r75-e2ee-batch-archive-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R75E2eeZipRepository repository;
    private R75E2eeZipService service;
    private R75E2eeZipController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r75e2e_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R75E2eeZipRepository(ds);
        service =
                new R75E2eeZipService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R75E2eeZipController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authTenantIsolationAndRealAes256GcmSealOpenTamperDetection() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/e2ee-batch-archive");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listArchives(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createArchive(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        // Real AES-256-GCM authenticated encryption + tamper rejection
        byte[] key32 = new byte[32];
        Arrays.fill(key32, (byte) 0x5A);
        byte[] aad = "tenant-a:archive-001".getBytes(StandardCharsets.UTF_8);
        byte[] plain = "CONFIDENTIAL_CLOSING_BINDER_PDF_BYTES".getBytes(StandardCharsets.UTF_8);
        byte[] sealed = service.sealArchiveBytes(plain, key32, aad);
        assertArrayEquals(plain, service.openArchiveBytes(sealed, key32, aad));

        byte[] tampered = sealed.clone();
        tampered[tampered.length - 1] ^= 0x01;
        ApiErrorException tamperEx =
                assertThrows(
                        ApiErrorException.class,
                        () -> service.openArchiveBytes(tampered, key32, aad));
        assertEquals(422, tamperEx.getHttpStatus());

        ResponseEntity<?> createdResp =
                controller.createArchive(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        E2eeArchiveRecord created = (E2eeArchiveRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getArchive(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createArchive(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-e2e-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createArchive(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-e2e-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateE2eeArchiveRequest mutated =
                new CreateE2eeArchiveRequest(
                        null,
                        "Other Archive",
                        "CHACHA20_POLY1305",
                        "HKDF_SHA256",
                        50,
                        90,
                        "SEALED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createArchive(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-e2e-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidCipherAndRetention() {
        CreateE2eeArchiveRequest badCipher =
                new CreateE2eeArchiveRequest(
                        null, "Weak Cipher", "DES_ECB", "PBKDF2_SHA256", 10, 30, "STAGING");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createArchive(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bc",
                                badCipher)
                        .getStatusCode());

        CreateE2eeArchiveRequest badRet =
                new CreateE2eeArchiveRequest(
                        null, "Bad Retention", "AES_256_GCM", "HKDF_SHA256", 10, 99999, "STAGING");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createArchive(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-br",
                                badRet)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        E2eeArchiveRecord created =
                (E2eeArchiveRecord)
                        controller
                                .createArchive(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateArchive(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateE2eeArchiveRequest(
                                1L, "M&A Closing Vault Sealed", 120, 365, "SEALED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        E2eeArchiveRecord v2 = (E2eeArchiveRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("SEALED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateArchive(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateE2eeArchiveRequest(1L, "Stale", null, null, null))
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
                        .deleteArchive(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getArchive(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R75E2eeZipService tightSvc =
                new R75E2eeZipService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R75E2eeZipController tightCtrl = new R75E2eeZipController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listArchives(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listArchives(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listArchives(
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
                        .listArchives(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R75E2eeZipController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r08-e2ee-encrypted-batch-archive"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/e2ee-batch-archive"));
    }

    private CreateE2eeArchiveRequest validReq() {
        return new CreateE2eeArchiveRequest(
                null, "M&A Closing Vault", "AES_256_GCM", "HKDF_SHA256", 75, 180, "STAGING");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/e2ee-batch-archive");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_75__create_rj_stirling_pdf_e2ee_archives_f75.sql";
        String sql;
        try (InputStream is = R75E2eeZipProductionTest.class.getResourceAsStream(path)) {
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
