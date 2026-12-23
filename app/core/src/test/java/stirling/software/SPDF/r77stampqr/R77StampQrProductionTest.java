package stirling.software.SPDF.r77stampqr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import stirling.software.SPDF.r77stampqr.R77StampQrModels.CreateStampQrAssetRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.StampQrAssetRecord;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UpdateStampQrAssetRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UsageSummaryResponse;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.VerifySealRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.VerifySealResponse;

import tools.jackson.databind.ObjectMapper;

class R77StampQrProductionTest {

    private static final String TEST_SECRET =
            "r77-custom-stamp-qr-seal-library-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R77StampQrRepository repository;
    private R77StampQrService service;
    private R77StampQrController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r77sqr_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R77StampQrRepository(ds);
        service =
                new R77StampQrService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R77StampQrController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authTenantIsolationAndRbacEnforced() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/stamp-qr-library");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listAssets(unauth, null, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createAsset(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createAsset(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        StampQrAssetRecord created = (StampQrAssetRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getAsset(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createAsset(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-e2e-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createAsset(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-e2e-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateStampQrAssetRequest mutated =
                new CreateStampQrAssetRequest(
                        null,
                        "Different Stamp",
                        "QR_CODE",
                        "https://verify.example.com/{{docId}}",
                        80,
                        false,
                        "APPROVED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createAsset(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-e2e-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidAssetTypeOpacityAndStatus() {
        CreateStampQrAssetRequest badType =
                new CreateStampQrAssetRequest(
                        null, "Bad Type", "FAX_BANNER", "APPROVED", 80, true, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createAsset(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bt",
                                badType)
                        .getStatusCode());

        CreateStampQrAssetRequest lowOpacity =
                new CreateStampQrAssetRequest(
                        null, "Too Faint", "WATERMARK", "CONFIDENTIAL", 2, false, "DRAFT");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createAsset(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-lo",
                                lowOpacity)
                        .getStatusCode());

        CreateStampQrAssetRequest badStatus =
                new CreateStampQrAssetRequest(
                        null, "Bad Status", "CORPORATE_SEAL", "ACME CORP", 90, true, "ARCHIVED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createAsset(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bs",
                                badStatus)
                        .getStatusCode());
    }

    @Test
    void sealHmacVerificationDetectsTampering() {
        StampQrAssetRecord created =
                (StampQrAssetRecord)
                        controller
                                .createAsset(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-seal-1",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> okResp =
                controller.verifySeal(
                        authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                        created.id(),
                        new VerifySealRequest(created.sealHmac()));
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        VerifySealResponse okBody = (VerifySealResponse) okResp.getBody();
        assertNotNull(okBody);
        assertTrue(okBody.valid());

        String tampered =
                created.sealHmac().substring(0, created.sealHmac().length() - 1)
                        + (created.sealHmac().endsWith("0") ? "1" : "0");
        VerifySealResponse badBody =
                (VerifySealResponse)
                        controller
                                .verifySeal(
                                        authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                        created.id(),
                                        new VerifySealRequest(tampered))
                                .getBody();
        assertNotNull(badBody);
        assertFalse(badBody.valid());
    }

    @Test
    void optimisticLockingPatchUsageAndCascadeDeleteLifecycle() {
        StampQrAssetRecord created =
                (StampQrAssetRecord)
                        controller
                                .createAsset(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateAsset(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateStampQrAssetRequest(
                                1L,
                                "Legal Seal Approved",
                                "VERIFIED {{timestamp}}",
                                65,
                                true,
                                "APPROVED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        StampQrAssetRecord v2 = (StampQrAssetRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("APPROVED", v2.status());
        assertEquals(65, v2.opacityPercent());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateAsset(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateStampQrAssetRequest(1L, "Stale", null, null, null, null))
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
                        .deleteAsset(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getAsset(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
        assertEquals(0L, repository.countUsageByTenant("tenant-a"));
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R77StampQrService tightSvc =
                new R77StampQrService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R77StampQrController tightCtrl = new R77StampQrController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listAssets(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listAssets(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listAssets(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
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
                        .listAssets(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R77StampQrController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/stamp-qr-library"));
    }

    private CreateStampQrAssetRequest validReq() {
        return new CreateStampQrAssetRequest(
                null,
                "Corporate Approval Seal",
                "CORPORATE_SEAL",
                "APPROVED BY {{actor}} AT {{timestamp}}",
                85,
                true,
                "DRAFT");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/stamp-qr-library");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_77__create_rj_stirling_pdf_stamp_qr_library_f77.sql";
        String sql;
        try (InputStream is = R77StampQrProductionTest.class.getResourceAsStream(path)) {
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
