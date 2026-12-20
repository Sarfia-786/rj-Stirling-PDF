package stirling.software.SPDF.r33i18n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r33i18n.R33I18nModels.CloudEventEnvelope;
import stirling.software.SPDF.r33i18n.R33I18nModels.CreatePackRequest;
import stirling.software.SPDF.r33i18n.R33I18nModels.I18nCompliancePack;
import stirling.software.SPDF.r33i18n.R33I18nModels.UpdatePackRequest;

import tools.jackson.databind.ObjectMapper;

class R33I18nProductionTest {

    private static final String TENANT_A = "tenant-r33-alpha";
    private static final String TENANT_B = "tenant-r33-beta";
    private static final String HMAC_SECRET =
            "r33-production-test-hmac-secret-key-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private DataSource dataSource;
    private R33I18nRepository repository;
    private R33I18nService service;
    private R33I18nController controller;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(HMAC_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);

        String dbName = "r33_i18n_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new H2DriverManagerDataSource("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        applyFlywayMigrationSql(dataSource);

        repository = new R33I18nRepository(dataSource);
        service = new R33I18nService(repository, objectMapper);
        controller = new R33I18nController(service, authGuard);
    }

    @Test
    void createDetectsRtlForArabicHebrewPersianUrduAndLtrForEnglish() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-1", Set.of("ADMIN"), Duration.ofHours(1));

        List<String> rtlLocales = List.of("ar-SA", "he-IL", "fa-IR", "ur-PK");
        for (String locale : rtlLocales) {
            String content = "{\"locale\":\"" + locale + "\",\"welcome\":\"hello\"}";
            String expectedSha = R33I18nService.sha256Hex(content);
            CreatePackRequest req =
                    new CreatePackRequest(
                            "idem-rtl-" + locale,
                            locale,
                            "GDPR",
                            "eu-central-1",
                            365,
                            content,
                            expectedSha,
                            "ACTIVE");

            ResponseEntity<Map<String, Object>> resp =
                    controller.createPack(authRequest(TENANT_A, token), null, req);

            assertEquals(HttpStatus.CREATED, resp.getStatusCode());
            assertNotNull(resp.getBody());
            assertEquals(Boolean.FALSE, resp.getBody().get("replayed"));

            I18nCompliancePack pack = (I18nCompliancePack) resp.getBody().get("pack");
            assertEquals("RTL", pack.direction());
            assertEquals(expectedSha, pack.bundleSha256());
            assertEquals(1L, pack.version());

            CloudEventEnvelope event = (CloudEventEnvelope) resp.getBody().get("event");
            assertEquals("1.0", event.specversion());
            assertEquals(R33I18nModels.CLOUDEVENT_TYPE, event.type());
            assertEquals(pack.id(), event.subject());
        }

        CreatePackRequest ltrReq =
                new CreatePackRequest(
                        "idem-ltr-en",
                        "en_us",
                        "SOC2",
                        "us-east-1",
                        90,
                        "{\"greeting\":\"Hi\"}",
                        null,
                        "ACTIVE");
        ResponseEntity<Map<String, Object>> ltrResp =
                controller.createPack(authRequest(TENANT_A, token), null, ltrReq);

        assertEquals(HttpStatus.CREATED, ltrResp.getStatusCode());
        I18nCompliancePack ltrPack = (I18nCompliancePack) ltrResp.getBody().get("pack");
        assertEquals("en-US", ltrPack.locale());
        assertEquals("LTR", ltrPack.direction());
        assertEquals(64, ltrPack.bundleSha256().length());
    }

    @Test
    void idempotentCreateReplays200AndRejectsPayloadConflict409() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "editor-1", Set.of("EDITOR"), Duration.ofHours(1));

        CreatePackRequest req =
                new CreatePackRequest(
                        null,
                        "hi-IN",
                        "DPDP_IN",
                        "ap-south-1",
                        180,
                        "{\"title\":\"Namaste\"}",
                        null,
                        "ACTIVE");

        ResponseEntity<Map<String, Object>> first =
                controller.createPack(authRequest(TENANT_A, token), "idem-key-001", req);
        assertEquals(HttpStatus.CREATED, first.getStatusCode());
        assertEquals("false", first.getHeaders().getFirst("X-Idempotency-Replayed"));
        I18nCompliancePack created = (I18nCompliancePack) first.getBody().get("pack");

        ResponseEntity<Map<String, Object>> replay =
                controller.createPack(authRequest(TENANT_A, token), "idem-key-001", req);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotency-Replayed"));
        assertEquals(Boolean.TRUE, replay.getBody().get("replayed"));
        I18nCompliancePack replayedPack = (I18nCompliancePack) replay.getBody().get("pack");
        assertEquals(created.id(), replayedPack.id());

        CreatePackRequest conflictingReq =
                new CreatePackRequest(
                        null,
                        "hi-IN",
                        "DPDP_IN",
                        "ap-south-1",
                        365,
                        "{\"title\":\"Changed\"}",
                        null,
                        "ACTIVE");
        ResponseEntity<Map<String, Object>> conflict =
                controller.createPack(authRequest(TENANT_A, token), "idem-key-001", conflictingReq);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", conflict.getBody().get("code"));
    }

    @Test
    void validationEnforcesComplianceRegimesRetentionBoundsAndSha256Integrity() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "operator-1", Set.of("OPERATOR"), Duration.ofHours(1));

        List<String> allValidRegimes =
                List.of("GDPR", "HIPAA", "DPDP_IN", "SOC2", "CCPA", "ISO27001");
        for (int i = 0; i < allValidRegimes.size(); i++) {
            int retention = (i % 2 == 0) ? 30 : 3650;
            CreatePackRequest validReq =
                    new CreatePackRequest(
                            "idem-regime-" + i,
                            "fr-FR",
                            allValidRegimes.get(i),
                            "eu-west-1",
                            retention,
                            null,
                            null,
                            "ACTIVE");
            ResponseEntity<Map<String, Object>> ok =
                    controller.createPack(authRequest(TENANT_A, token), null, validReq);
            assertEquals(HttpStatus.CREATED, ok.getStatusCode());
        }

        CreatePackRequest badRegime =
                new CreatePackRequest(
                        "idem-bad-regime", "en-US", "PCI_DSS", "us-east-1", 90, null, null, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPack(authRequest(TENANT_A, token), null, badRegime)
                        .getStatusCode());

        CreatePackRequest lowRetention =
                new CreatePackRequest(
                        "idem-low-ret", "en-US", "GDPR", "eu-central-1", 29, null, null, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPack(authRequest(TENANT_A, token), null, lowRetention)
                        .getStatusCode());

        CreatePackRequest highRetention =
                new CreatePackRequest(
                        "idem-high-ret", "en-US", "GDPR", "eu-central-1", 3651, null, null, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPack(authRequest(TENANT_A, token), null, highRetention)
                        .getStatusCode());

        CreatePackRequest mismatchedSha =
                new CreatePackRequest(
                        "idem-bad-sha",
                        "en-US",
                        "HIPAA",
                        "us-west-2",
                        120,
                        "{\"k\":\"v\"}",
                        "0".repeat(64),
                        null);
        ResponseEntity<Map<String, Object>> shaResp =
                controller.createPack(authRequest(TENANT_A, token), null, mismatchedSha);
        assertEquals(HttpStatus.BAD_REQUEST, shaResp.getStatusCode());
        assertEquals("BUNDLE_SHA256_MISMATCH", shaResp.getBody().get("code"));
    }

    @Test
    void optimisticLockingPatchSucceedsAndStaleVersionReturns409() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "editor-2", Set.of("EDITOR"), Duration.ofHours(1));

        CreatePackRequest createReq =
                new CreatePackRequest(
                        "idem-patch-1", "en-GB", "GDPR", "eu-west-2", 180, null, null, "DRAFT");
        I18nCompliancePack created =
                (I18nCompliancePack)
                        controller
                                .createPack(authRequest(TENANT_A, token), null, createReq)
                                .getBody()
                                .get("pack");
        assertEquals("LTR", created.direction());
        assertEquals(1L, created.version());

        UpdatePackRequest patchReq =
                new UpdatePackRequest(
                        1L, "ar-AE", "ISO27001", "me-central-1", 730, null, null, "ACTIVE");
        ResponseEntity<Map<String, Object>> updatedResp =
                controller.updatePack(authRequest(TENANT_A, token), created.id(), null, patchReq);
        assertEquals(HttpStatus.OK, updatedResp.getStatusCode());
        I18nCompliancePack updated = (I18nCompliancePack) updatedResp.getBody().get("pack");
        assertEquals(2L, updated.version());
        assertEquals("ar-AE", updated.locale());
        assertEquals("RTL", updated.direction());
        assertEquals("ISO27001", updated.complianceRegime());
        assertEquals("ACTIVE", updated.status());

        UpdatePackRequest stalePatch =
                new UpdatePackRequest(1L, "de-DE", null, null, null, null, null, null);
        ResponseEntity<Map<String, Object>> conflictResp =
                controller.updatePack(authRequest(TENANT_A, token), created.id(), null, stalePatch);
        assertEquals(HttpStatus.CONFLICT, conflictResp.getStatusCode());
        assertEquals("OPTIMISTIC_LOCK_CONFLICT", conflictResp.getBody().get("code"));
    }

    @Test
    void softDeleteHidesPackAndSubsequentGetReturns404() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-del", Set.of("ADMIN"), Duration.ofHours(1));

        CreatePackRequest createReq =
                new CreatePackRequest(
                        "idem-del-1", "ja-JP", "ISO27001", "ap-northeast-1", 365, null, null, null);
        I18nCompliancePack created =
                (I18nCompliancePack)
                        controller
                                .createPack(authRequest(TENANT_A, token), null, createReq)
                                .getBody()
                                .get("pack");

        ResponseEntity<Map<String, Object>> delResp =
                controller.deletePack(authRequest(TENANT_A, token), created.id());
        assertEquals(HttpStatus.OK, delResp.getStatusCode());
        assertEquals(Boolean.TRUE, delResp.getBody().get("deleted"));
        assertEquals("DELETED", delResp.getBody().get("status"));

        ResponseEntity<Map<String, Object>> getAfterDelete =
                controller.getPack(authRequest(TENANT_A, token), created.id());
        assertEquals(HttpStatus.NOT_FOUND, getAfterDelete.getStatusCode());
    }

    @Test
    void failClosedAuthRejectsMissingToken401ViewerWrite403AndTenantMismatch403() {
        MockHttpServletRequest unauthReq = new MockHttpServletRequest();
        unauthReq.addHeader("X-Tenant-Id", TENANT_A);
        ResponseEntity<Map<String, Object>> unauthResp =
                controller.listPacks(unauthReq, null, null, null, 50, 0);
        assertEquals(HttpStatus.UNAUTHORIZED, unauthResp.getStatusCode());

        String viewerToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "viewer-1", Set.of("VIEWER"), Duration.ofHours(1));
        CreatePackRequest writeReq =
                new CreatePackRequest(
                        "idem-viewer", "en-US", "CCPA", "us-west-1", 90, null, null, null);
        ResponseEntity<Map<String, Object>> forbiddenWrite =
                controller.createPack(authRequest(TENANT_A, viewerToken), null, writeReq);
        assertEquals(HttpStatus.FORBIDDEN, forbiddenWrite.getStatusCode());
        assertEquals("FORBIDDEN_ROLE", forbiddenWrite.getBody().get("code"));

        ResponseEntity<Map<String, Object>> allowedRead =
                controller.listPacks(authRequest(TENANT_A, viewerToken), null, null, null, 50, 0);
        assertEquals(HttpStatus.OK, allowedRead.getStatusCode());

        String tenantAToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        ResponseEntity<Map<String, Object>> tenantMismatch =
                controller.listPacks(authRequest(TENANT_B, tenantAToken), null, null, null, 50, 0);
        assertEquals(HttpStatus.FORBIDDEN, tenantMismatch.getStatusCode());
    }

    @Test
    void tenantIsolationBlocksCrossTenantReadUpdateAndDelete() {
        String tokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        String tokenB =
                tokenCodec.issueBearerToken(
                        TENANT_B, "admin-b", Set.of("ADMIN"), Duration.ofHours(1));

        CreatePackRequest createReq =
                new CreatePackRequest(
                        "idem-iso-1", "he-IL", "GDPR", "eu-central-1", 365, null, null, "ACTIVE");
        I18nCompliancePack packA =
                (I18nCompliancePack)
                        controller
                                .createPack(authRequest(TENANT_A, tokenA), null, createReq)
                                .getBody()
                                .get("pack");

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller.getPack(authRequest(TENANT_B, tokenB), packA.id()).getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .updatePack(
                                authRequest(TENANT_B, tokenB),
                                packA.id(),
                                null,
                                new UpdatePackRequest(
                                        1L, "en-US", null, null, null, null, null, null))
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller.deletePack(authRequest(TENANT_B, tokenB), packA.id()).getStatusCode());

        ResponseEntity<Map<String, Object>> listB =
                controller.listPacks(authRequest(TENANT_B, tokenB), null, null, null, 50, 0);
        assertEquals(0, listB.getBody().get("count"));
    }

    @Test
    void immutableUsageLedgerTracksOperationsPerTenant() {
        String tokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-usage", Set.of("ADMIN"), Duration.ofHours(1));
        String tokenB =
                tokenCodec.issueBearerToken(
                        TENANT_B, "admin-b", Set.of("ADMIN"), Duration.ofHours(1));

        CreatePackRequest req =
                new CreatePackRequest(
                        "idem-usg-1", "ur-PK", "DPDP_IN", "ap-south-1", 180, null, null, "ACTIVE");
        I18nCompliancePack pack =
                (I18nCompliancePack)
                        controller
                                .createPack(authRequest(TENANT_A, tokenA), null, req)
                                .getBody()
                                .get("pack");
        controller.getPack(authRequest(TENANT_A, tokenA), pack.id());
        controller.listPacks(authRequest(TENANT_A, tokenA), "ur-PK", "DPDP_IN", null, 20, 0);

        ResponseEntity<Map<String, Object>> usageA =
                controller.getUsage(authRequest(TENANT_A, tokenA), 100);
        assertEquals(HttpStatus.OK, usageA.getStatusCode());
        assertEquals(3L, usageA.getBody().get("totalOperations"));
        assertEquals(3L, usageA.getBody().get("totalUnits"));
        @SuppressWarnings("unchecked")
        Map<String, Long> byOp = (Map<String, Long>) usageA.getBody().get("byOperation");
        assertEquals(1L, byOp.get("CREATE"));
        assertEquals(1L, byOp.get("GET"));
        assertEquals(1L, byOp.get("LIST"));

        ResponseEntity<Map<String, Object>> usageB =
                controller.getUsage(authRequest(TENANT_B, tokenB), 100);
        assertEquals(0L, usageB.getBody().get("totalOperations"));
    }

    @Test
    void rateLimiterReturns429TooManyRequestsWhenQuotaExceeded() {
        R33I18nService tightService =
                new R33I18nService(repository, objectMapper, Clock.systemUTC(), 2, 60_000L);
        R33I18nController tightController = new R33I18nController(tightService, authGuard);

        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-rl", Set.of("ADMIN"), Duration.ofHours(1));

        assertEquals(
                HttpStatus.OK,
                tightController
                        .listPacks(authRequest(TENANT_A, token), null, null, null, 10, 0)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightController
                        .listPacks(authRequest(TENANT_A, token), null, null, null, 10, 0)
                        .getStatusCode());

        ResponseEntity<Map<String, Object>> limited =
                tightController.listPacks(authRequest(TENANT_A, token), null, null, null, 10, 0);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, limited.getStatusCode());
        assertEquals("RATE_LIMIT_EXCEEDED", limited.getBody().get("code"));
        assertNotNull(limited.getHeaders().getFirst("Retry-After"));
    }

    @Test
    void sseStreamSubscribesAndFansOutCloudEventsPerTenant() {
        String tokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "admin-sse", Set.of("ADMIN"), Duration.ofHours(1));

        SseEmitter emitter = controller.streamEvents(authRequest(TENANT_A, tokenA));
        assertNotNull(emitter);
        assertTrue(service.activeSubscriberCount(TENANT_A) >= 1);
        assertEquals(0, service.activeSubscriberCount(TENANT_B));

        CreatePackRequest req =
                new CreatePackRequest(
                        "idem-sse-1", "fa-IR", "HIPAA", "me-central-1", 365, null, null, "ACTIVE");
        ResponseEntity<Map<String, Object>> created =
                controller.createPack(authRequest(TENANT_A, tokenA), null, req);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        CloudEventEnvelope event = (CloudEventEnvelope) created.getBody().get("event");
        assertEquals(R33I18nModels.CLOUDEVENT_TYPE, event.type());
        assertFalse(event.id().isBlank());
    }

    private static MockHttpServletRequest authRequest(String tenantId, String bearerToken) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Tenant-Id", tenantId);
        request.addHeader("Authorization", "Bearer " + bearerToken);
        request.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return request;
    }

    private static void applyFlywayMigrationSql(DataSource ds) throws IOException, SQLException {
        String rawSql = loadMigrationSql();
        String strippedSql =
                rawSql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"));
        try (Connection conn = ds.getConnection();
                Statement st = conn.createStatement()) {
            for (String statement : strippedSql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }

    private static String loadMigrationSql() throws IOException {
        String resource =
                "db/migration/V43_33__create_rj_stirling_pdf_i18n_compliance_packs_f33.sql";
        try (InputStream in =
                R33I18nProductionTest.class.getClassLoader().getResourceAsStream(resource)) {
            if (in != null) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Path migrationPath = Path.of("src/main/resources/" + resource);
        if (!Files.exists(migrationPath)) {
            migrationPath = Path.of("app/core/src/main/resources/" + resource);
        }
        return Files.readString(migrationPath, StandardCharsets.UTF_8);
    }

    private static final class H2DriverManagerDataSource implements DataSource {
        private final String url;

        private H2DriverManagerDataSource(String url) {
            this.url = url;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("Not supported");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
