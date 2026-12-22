package stirling.software.SPDF.r67emlpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.CreateEmlPackRequest;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackException;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.EmlPackUsageRecord;
import stirling.software.SPDF.r67emlpack.R67EmlPackModels.UpdateEmlPackRequest;
import stirling.software.SPDF.r67emlpack.R67EmlPackService.CreateResult;

import tools.jackson.databind.ObjectMapper;

/**
 * Production integration tests for R43-F67 backed by real embedded H2 2.4.240 executing the exact
 * V43_67 Flyway SQL migration.
 */
class R67EmlPackProductionTest {

    private static final String MIGRATION_RESOURCE =
            "/db/migration/V43_67__create_rj_stirling_pdf_eml_packs_f67.sql";
    private static final byte[] TEST_HMAC_KEY =
            "r67-eml-pack-production-test-hmac-key-32b!".getBytes(StandardCharsets.UTF_8);

    private JdbcDataSource dataSource;
    private Connection keepAliveConnection;
    private ObjectMapper objectMapper;
    private R67EmlPackRepository repository;
    private R67EmlPackService service;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R67EmlPackController controller;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r67eml_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        applyMigration(keepAliveConnection);

        objectMapper = new ObjectMapper();
        repository = new R67EmlPackRepository(dataSource);
        service = new R67EmlPackService(repository, objectMapper, TEST_HMAC_KEY);
        tokenCodec = new PlatformTokenCodec(TEST_HMAC_KEY, objectMapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        controller = new R67EmlPackController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void createAndReadPackPersistsInH2WithValidHmacSeal() {
        CreateEmlPackRequest req =
                new CreateEmlPackRequest(
                        "idem-create-1",
                        "Q4 Board Correspondence",
                        "EML",
                        12,
                        true,
                        true,
                        "From: board@example.com\r\nSubject: Q4");

        CreateResult created = service.createPack("tenant-a", "user-1", "corr-1", null, req);

        assertFalse(created.idempotentReplay());
        assertEquals("DRAFT", created.record().status());
        assertEquals(1L, created.record().version());
        assertEquals(64, created.record().payloadSha256().length());
        assertEquals(64, created.record().packHmac().length());
        assertTrue(service.verifyPackSeal(created.record()));

        EmlPackRecord loaded =
                service.getPack("tenant-a", created.record().id(), "user-1", "corr-2");
        assertEquals(created.record().id(), loaded.id());
        assertEquals("Q4 Board Correspondence", loaded.packName());
        assertEquals("EML", loaded.sourceFormat());
        assertEquals(12, loaded.attachmentCount());

        List<EmlPackUsageRecord> usage = service.listUsage("tenant-a", created.record().id());
        assertEquals(2, usage.size());
    }

    @Test
    void idempotencyKeyReplaysSamePayloadAndRejectsDifferentPayload() {
        CreateEmlPackRequest req =
                new CreateEmlPackRequest(
                        "idem-replay-1",
                        "Legal Discovery Bundle",
                        "MBOX",
                        45,
                        true,
                        true,
                        "payload-v1");

        CreateResult first = service.createPack("tenant-a", "user-1", "corr-1", null, req);
        CreateResult replay = service.createPack("tenant-a", "user-1", "corr-2", null, req);

        assertFalse(first.idempotentReplay());
        assertTrue(replay.idempotentReplay());
        assertEquals(first.record().id(), replay.record().id());

        CreateEmlPackRequest conflicting =
                new CreateEmlPackRequest(
                        "idem-replay-1",
                        "Legal Discovery Bundle",
                        "MBOX",
                        99,
                        true,
                        true,
                        "payload-v2");
        EmlPackException conflictEx =
                assertThrows(
                        EmlPackException.class,
                        () ->
                                service.createPack(
                                        "tenant-a", "user-1", "corr-3", null, conflicting));
        assertEquals(409, conflictEx.getHttpStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", conflictEx.getErrorCode());
    }

    @Test
    void optimisticLockingAndStatusLifecycleWorkStrictly() {
        CreateResult created =
                service.createPack(
                        "tenant-a",
                        "user-1",
                        "corr-1",
                        null,
                        new CreateEmlPackRequest(
                                "idem-life-1", "Contract Archive", "MSG", 3, true, false, null));

        EmlPackRecord packaged =
                service.updatePack(
                        "tenant-a",
                        created.record().id(),
                        "user-2",
                        "corr-2",
                        new UpdateEmlPackRequest(null, null, 5, null, null, "PACKAGED", 1L));
        assertEquals("PACKAGED", packaged.status());
        assertEquals(2L, packaged.version());
        assertEquals(5, packaged.attachmentCount());
        assertTrue(service.verifyPackSeal(packaged));

        EmlPackException staleVersion =
                assertThrows(
                        EmlPackException.class,
                        () ->
                                service.updatePack(
                                        "tenant-a",
                                        created.record().id(),
                                        "user-2",
                                        "corr-3",
                                        new UpdateEmlPackRequest(
                                                "Stale", null, null, null, null, "SEALED", 1L)));
        assertEquals(409, staleVersion.getHttpStatus());
        assertEquals("VERSION_CONFLICT", staleVersion.getErrorCode());

        EmlPackRecord sealed =
                service.updatePack(
                        "tenant-a",
                        created.record().id(),
                        "user-2",
                        "corr-4",
                        new UpdateEmlPackRequest(null, null, null, null, null, "SEALED", 2L));
        assertEquals("SEALED", sealed.status());
        assertEquals(3L, sealed.version());

        EmlPackException illegalRevert =
                assertThrows(
                        EmlPackException.class,
                        () ->
                                service.updatePack(
                                        "tenant-a",
                                        created.record().id(),
                                        "user-2",
                                        "corr-5",
                                        new UpdateEmlPackRequest(
                                                null, null, null, null, null, "DRAFT", 3L)));
        assertEquals(409, illegalRevert.getHttpStatus());
        assertEquals("INVALID_STATUS_TRANSITION", illegalRevert.getErrorCode());
    }

    @Test
    void tenantIsolationAndCascadeDeleteAreEnforcedInH2() {
        CreateResult created =
                service.createPack(
                        "tenant-alpha",
                        "alice",
                        "corr-1",
                        null,
                        new CreateEmlPackRequest(
                                "idem-iso-1",
                                "Alpha Mail Pack",
                                "MIME_BUNDLE",
                                7,
                                true,
                                true,
                                "secret-alpha"));

        EmlPackException notFoundOtherTenant =
                assertThrows(
                        EmlPackException.class,
                        () ->
                                service.getPack(
                                        "tenant-beta", created.record().id(), "bob", "corr-2"));
        assertEquals(404, notFoundOtherTenant.getHttpStatus());

        assertTrue(service.listPacks("tenant-beta", null, 50).isEmpty());
        assertEquals(1, service.listPacks("tenant-alpha", null, 50).size());

        service.deletePack("tenant-alpha", created.record().id());
        assertTrue(service.listPacks("tenant-alpha", null, 50).isEmpty());
        assertTrue(repository.listUsageByPack("tenant-alpha", created.record().id()).isEmpty());
    }

    @Test
    void databaseCheckConstraintsRejectInvalidAttachmentCountAndFormat() {
        EmlPackException invalidFormat =
                assertThrows(
                        EmlPackException.class,
                        () ->
                                repository.insertPack(
                                        new EmlPackRecord(
                                                "bad_fmt",
                                                "tenant-a",
                                                "idem-bad-1",
                                                "Bad Format",
                                                "INVALID_FMT",
                                                1,
                                                true,
                                                true,
                                                "hmac",
                                                "DRAFT",
                                                "sha",
                                                1L,
                                                "u1",
                                                java.time.Instant.now(),
                                                java.time.Instant.now())));
        assertEquals(409, invalidFormat.getHttpStatus());

        EmlPackException tooManyAttachments =
                assertThrows(
                        EmlPackException.class,
                        () ->
                                repository.insertPack(
                                        new EmlPackRecord(
                                                "bad_cnt",
                                                "tenant-a",
                                                "idem-bad-2",
                                                "Too Many",
                                                "EML",
                                                501,
                                                true,
                                                true,
                                                "hmac",
                                                "DRAFT",
                                                "sha",
                                                1L,
                                                "u1",
                                                java.time.Instant.now(),
                                                java.time.Instant.now())));
        assertEquals(409, tooManyAttachments.getHttpStatus());
    }

    @Test
    void controllerEnforcesFailClosedAuthAndTenantHeaderBinding() {
        MockHttpServletRequest unauthReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/eml-pack");
        ResponseEntity<?> unauthRes = controller.listPacks(null, 50, unauthReq);
        assertEquals(401, unauthRes.getStatusCode().value());

        String viewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "viewer-1", Set.of("VIEWER"), Duration.ofMinutes(15));
        MockHttpServletRequest writeAsViewer =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/eml-pack");
        writeAsViewer.addHeader("Authorization", "Bearer " + viewerToken);
        writeAsViewer.addHeader("X-Tenant-Id", "tenant-a");
        ResponseEntity<?> forbiddenRes =
                controller.createPack(
                        new CreateEmlPackRequest(
                                "idem-ctrl-1", "Pack", "EML", 1, true, true, "body"),
                        writeAsViewer);
        assertEquals(403, forbiddenRes.getStatusCode().value());

        String editorToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "editor-1", Set.of("EDITOR"), Duration.ofMinutes(15));
        MockHttpServletRequest mismatchTenant =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/eml-pack");
        mismatchTenant.addHeader("Authorization", "Bearer " + editorToken);
        mismatchTenant.addHeader("X-Tenant-Id", "tenant-other");
        ResponseEntity<?> mismatchRes = controller.listPacks(null, 50, mismatchTenant);
        assertEquals(403, mismatchRes.getStatusCode().value());

        MockHttpServletRequest validCreate =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/eml-pack");
        validCreate.addHeader("Authorization", "Bearer " + editorToken);
        validCreate.addHeader("X-Tenant-Id", "tenant-a");
        ResponseEntity<?> createdRes =
                controller.createPack(
                        new CreateEmlPackRequest(
                                "idem-ctrl-ok", "Verified Pack", "EML", 2, true, true, "eml"),
                        validCreate);
        assertEquals(201, createdRes.getStatusCode().value());
        assertNotNull(createdRes.getBody());
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String sql = readMigrationSql();
        try (Statement stmt = conn.createStatement()) {
            for (String statement : sql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }
    }

    private static String readMigrationSql() throws IOException {
        try (InputStream is =
                R67EmlPackProductionTest.class.getResourceAsStream(MIGRATION_RESOURCE)) {
            if (is != null) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Path fallback =
                Path.of(
                        "/tmp/stirling-prod/app/core/src/main/resources/db/migration/V43_67__create_rj_stirling_pdf_eml_packs_f67.sql");
        return Files.readString(fallback, StandardCharsets.UTF_8);
    }
}
