package stirling.software.SPDF.r68fontflat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.r68fontflat.R68FontFlatModels.CreateProfileRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FlattenStrategy;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatException;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatProfileRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatUsageRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.OperationResult;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.ProfileStatus;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.TransitionRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.UpdateProfileRequest;

import tools.jackson.databind.ObjectMapper;

/**
 * Production integration tests for R43-F68 against real embedded H2 2.4.240 executing the Flyway
 * migration DDL directly.
 */
class R68FontFlatProductionTest {

    private static final String MIGRATION_RESOURCE =
            "/db/migration/V43_68__create_rj_stirling_pdf_font_flatteners_f68.sql";

    private Connection keepAliveConnection;
    private R68FontFlatRepository repository;
    private R68FontFlatService service;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r68fnt_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        repository = new R68FontFlatRepository(ds);
        service = new R68FontFlatService(repository, new ObjectMapper(), "test-hmac-secret-r68");
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void createAndIdempotentReplayPersistToH2AndAuditUsage() {
        CreateProfileRequest req =
                new CreateProfileRequest(
                        "idem-create-001",
                        "Archive Subset Profile",
                        FlattenStrategy.SUBSET_EMBED,
                        40,
                        true,
                        true);

        OperationResult first = service.createProfile("tenant-a", "user-1", "corr-1", null, req);
        assertFalse(first.idempotentReplay());
        assertEquals(ProfileStatus.DRAFT, first.profile().status());
        assertEquals(1L, first.profile().version());
        assertTrue(service.verifyFontHmac(first.profile()));

        OperationResult replay =
                service.createProfile("tenant-a", "user-1", "corr-2", "idem-create-001", req);
        assertTrue(replay.idempotentReplay());
        assertEquals(first.profile().id(), replay.profile().id());

        List<FontFlatUsageRecord> usage = service.listUsage("tenant-a", first.profile().id(), 10);
        assertEquals(2, usage.size());
    }

    @Test
    void idempotencyKeyWithDifferentPayloadThrowsConflict() {
        CreateProfileRequest first =
                new CreateProfileRequest(
                        "idem-conflict-001",
                        "Initial Profile",
                        FlattenStrategy.SUBSET_EMBED,
                        25,
                        true,
                        true);
        service.createProfile("tenant-a", "user-1", "corr-1", null, first);

        CreateProfileRequest conflicting =
                new CreateProfileRequest(
                        "idem-conflict-001",
                        "Modified Profile",
                        FlattenStrategy.OUTLINE_CURVES,
                        80,
                        false,
                        true);
        FontFlatException ex =
                assertThrows(
                        FontFlatException.class,
                        () ->
                                service.createProfile(
                                        "tenant-a", "user-1", "corr-2", null, conflicting));
        assertEquals(409, ex.getHttpStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", ex.getErrorCode());
    }

    @Test
    void tenantIsolationPreventsCrossTenantReadAndList() {
        OperationResult created =
                service.createProfile(
                        "tenant-alpha",
                        "alice",
                        "corr-alpha",
                        null,
                        new CreateProfileRequest(
                                "idem-tenant-1",
                                "Alpha Outline",
                                FlattenStrategy.OUTLINE_CURVES,
                                100,
                                false,
                                true));

        assertEquals(1, service.listProfiles("tenant-alpha", null, null, 20).size());
        assertEquals(0, service.listProfiles("tenant-beta", null, null, 20).size());

        FontFlatException ex =
                assertThrows(
                        FontFlatException.class,
                        () ->
                                service.getProfile(
                                        "tenant-beta", created.profile().id(), "bob", "corr-bob"));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void lifecycleTransitionsAndOptimisticLockingWorkAsExpected() {
        OperationResult created =
                service.createProfile(
                        "tenant-life",
                        "op-1",
                        "corr-life-1",
                        null,
                        new CreateProfileRequest(
                                "idem-life-1",
                                "Full Embed PDF/A",
                                FlattenStrategy.FULL_EMBED,
                                50,
                                true,
                                false));
        String id = created.profile().id();

        FontFlatProfileRecord processed =
                service.transitionStatus(
                        "tenant-life",
                        id,
                        "op-1",
                        "corr-life-2",
                        new TransitionRequest(ProfileStatus.PROCESSED, 1L));
        assertEquals(ProfileStatus.PROCESSED, processed.status());
        assertEquals(2L, processed.version());

        FontFlatException stale =
                assertThrows(
                        FontFlatException.class,
                        () ->
                                service.updateProfile(
                                        "tenant-life",
                                        id,
                                        "op-1",
                                        "corr-stale",
                                        new UpdateProfileRequest(
                                                "Stale Update", null, null, null, null, null, 1L)));
        assertEquals(409, stale.getHttpStatus());
        assertEquals("VERSION_CONFLICT", stale.getErrorCode());

        FontFlatProfileRecord verified =
                service.transitionStatus(
                        "tenant-life",
                        id,
                        "op-2",
                        "corr-life-3",
                        new TransitionRequest(ProfileStatus.VERIFIED, 2L));
        assertEquals(ProfileStatus.VERIFIED, verified.status());
        assertEquals(3L, verified.version());

        FontFlatException invalidBack =
                assertThrows(
                        FontFlatException.class,
                        () ->
                                service.transitionStatus(
                                        "tenant-life",
                                        id,
                                        "op-2",
                                        "corr-life-4",
                                        new TransitionRequest(ProfileStatus.DRAFT, 3L)));
        assertEquals(409, invalidBack.getHttpStatus());
        assertEquals("INVALID_STATUS_TRANSITION", invalidBack.getErrorCode());
    }

    @Test
    void validationAndDeleteCascadeUsageRecords() {
        FontFlatException badThreshold =
                assertThrows(
                        FontFlatException.class,
                        () ->
                                service.createProfile(
                                        "tenant-del",
                                        "op-del",
                                        "corr-bad",
                                        null,
                                        new CreateProfileRequest(
                                                "idem-bad-pct",
                                                "Invalid Pct",
                                                FlattenStrategy.SUBSET_EMBED,
                                                101,
                                                true,
                                                true)));
        assertEquals(400, badThreshold.getHttpStatus());

        OperationResult created =
                service.createProfile(
                        "tenant-del",
                        "op-del",
                        "corr-del-1",
                        null,
                        new CreateProfileRequest(
                                "idem-del-1",
                                "Temporary Profile",
                                FlattenStrategy.SUBSET_EMBED,
                                15,
                                true,
                                true));
        String id = created.profile().id();
        assertNotNull(repository.findById("tenant-del", id).orElse(null));
        assertEquals(1, service.listUsage("tenant-del", id, 10).size());

        service.deleteProfile("tenant-del", id, "op-del", "corr-del-2");
        assertTrue(repository.findById("tenant-del", id).isEmpty());
        assertTrue(repository.listUsageByProfile("tenant-del", id, 10).isEmpty());
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String sql;
        try (InputStream is =
                R68FontFlatProductionTest.class.getResourceAsStream(MIGRATION_RESOURCE)) {
            if (is == null) {
                throw new IOException("Migration resource not found: " + MIGRATION_RESOURCE);
            }
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Statement stmt = conn.createStatement()) {
            for (String statement : sql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }
    }
}
