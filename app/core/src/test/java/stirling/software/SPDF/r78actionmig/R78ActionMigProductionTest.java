package stirling.software.SPDF.r78actionmig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationResponse;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.ActionMigrationUsageRecord;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.CreateActionMigrationRequest;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.MigrationStatus;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.SourceVendor;
import stirling.software.SPDF.r78actionmig.R78ActionMigModels.UpdateActionMigrationStatusRequest;
import stirling.software.SPDF.r78actionmig.R78ActionMigService.ConflictException;
import stirling.software.SPDF.r78actionmig.R78ActionMigService.NotFoundException;

import tools.jackson.databind.ObjectMapper;

/** Production integration tests for R43-F78 backed by real embedded H2 2.4.240. */
class R78ActionMigProductionTest {

    private static final String MIGRATION_SQL_PATH =
            "db/migration/V43_78__create_rj_stirling_pdf_action_migrations_f78.sql";

    private JdbcDataSource dataSource;
    private Connection keepAliveConnection;
    private R78ActionMigRepository repository;
    private R78ActionMigService service;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r78mig_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        executeMigrationSql(keepAliveConnection);

        repository = new R78ActionMigRepository(dataSource);
        service = new R78ActionMigService(repository, new ObjectMapper(), "test-hmac-secret-r78");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void testCreateAndFetchMigrationPersistsToH2WithSha256AndHmac() {
        CreateActionMigrationRequest request =
                new CreateActionMigrationRequest(
                        "idem-create-1",
                        "Acrobat Batch Redact",
                        SourceVendor.ADOBE_ACROBAT,
                        12,
                        Boolean.TRUE,
                        Boolean.TRUE,
                        Map.of(
                                "wizard",
                                "batch-redact",
                                "steps",
                                List.of("ocr", "redact", "save")));

        ActionMigrationResponse created =
                service.createMigration("tenant-alpha", "alice", "corr-1", request);

        assertNotNull(created.id());
        assertFalse(created.replayed());
        assertEquals(MigrationStatus.DRAFT, created.status());
        assertEquals(1, created.version());
        assertEquals(64, created.payloadSha256().length());
        assertEquals(64, created.migrationHmac().length());

        ActionMigrationResponse fetched =
                service.getMigration("tenant-alpha", created.id(), "bob", "corr-2");
        assertEquals(created.id(), fetched.id());
        assertEquals(created.payloadSha256(), fetched.payloadSha256());
        assertEquals(created.migrationHmac(), fetched.migrationHmac());
        assertEquals(SourceVendor.ADOBE_ACROBAT, fetched.sourceVendor());
    }

    @Test
    void testCreateIsIdempotentPerTenantAndIdempotencyKey() {
        CreateActionMigrationRequest request =
                new CreateActionMigrationRequest(
                        "idem-dup-1",
                        "Foxit Flatten Flow",
                        SourceVendor.FOXIT_EDITOR,
                        5,
                        Boolean.FALSE,
                        Boolean.TRUE,
                        Map.of("flow", "flatten"));

        ActionMigrationResponse first =
                service.createMigration("tenant-alpha", "alice", "corr-10", request);
        ActionMigrationResponse replay =
                service.createMigration("tenant-alpha", "alice", "corr-11", request);
        ActionMigrationResponse otherTenant =
                service.createMigration("tenant-beta", "carol", "corr-12", request);

        assertFalse(first.replayed());
        assertTrue(replay.replayed());
        assertEquals(first.id(), replay.id());
        assertNotEquals(first.id(), otherTenant.id());
    }

    @Test
    void testStatusTransitionsAndOptimisticLocking() {
        ActionMigrationResponse created =
                service.createMigration(
                        "tenant-alpha",
                        "alice",
                        "corr-20",
                        new CreateActionMigrationRequest(
                                "idem-tx-1",
                                "Nitro Watermark Job",
                                SourceVendor.NITRO_PDF,
                                8,
                                Boolean.TRUE,
                                Boolean.TRUE,
                                Map.of("job", "watermark")));

        ActionMigrationResponse validated =
                service.transitionStatus(
                        "tenant-alpha",
                        created.id(),
                        "alice",
                        "corr-21",
                        new UpdateActionMigrationStatusRequest(MigrationStatus.VALIDATED, 1));
        assertEquals(MigrationStatus.VALIDATED, validated.status());
        assertEquals(2, validated.version());

        assertThrows(
                ConflictException.class,
                () ->
                        service.transitionStatus(
                                "tenant-alpha",
                                created.id(),
                                "alice",
                                "corr-22",
                                new UpdateActionMigrationStatusRequest(
                                        MigrationStatus.MIGRATED, 1)));

        ActionMigrationResponse migrated =
                service.transitionStatus(
                        "tenant-alpha",
                        created.id(),
                        "alice",
                        "corr-23",
                        new UpdateActionMigrationStatusRequest(MigrationStatus.MIGRATED, 2));
        assertEquals(MigrationStatus.MIGRATED, migrated.status());
        assertEquals(3, migrated.version());

        assertThrows(
                ConflictException.class,
                () ->
                        service.transitionStatus(
                                "tenant-alpha",
                                created.id(),
                                "alice",
                                "corr-24",
                                new UpdateActionMigrationStatusRequest(MigrationStatus.FAILED, 3)));
    }

    @Test
    void testStepCountCheckConstraintEnforcedByH2() {
        Instant now = Instant.now();
        ActionMigrationRecord invalidSteps =
                new ActionMigrationRecord(
                        UUID.randomUUID().toString(),
                        "tenant-alpha",
                        "idem-bad-step",
                        "Too Many Steps",
                        SourceVendor.BLUEBEAM,
                        201,
                        true,
                        true,
                        "a".repeat(64),
                        MigrationStatus.DRAFT,
                        "b".repeat(64),
                        1,
                        "alice",
                        now,
                        now);

        assertThrows(IllegalStateException.class, () -> repository.insert(invalidSteps));
    }

    @Test
    void testTenantIsolationAcrossReadsAndDeletes() {
        ActionMigrationResponse created =
                service.createMigration(
                        "tenant-alpha",
                        "alice",
                        "corr-30",
                        new CreateActionMigrationRequest(
                                "idem-iso-1",
                                "Bluebeam Stamp Action",
                                SourceVendor.BLUEBEAM,
                                3,
                                Boolean.TRUE,
                                Boolean.FALSE,
                                Map.of("stamp", "approved")));

        assertThrows(
                NotFoundException.class,
                () -> service.getMigration("tenant-beta", created.id(), "eve", "corr-31"));
        assertThrows(
                NotFoundException.class,
                () -> service.deleteMigration("tenant-beta", created.id()));
        assertEquals(1, service.listMigrations("tenant-alpha", null, 10, "corr-32").size());
        assertEquals(0, service.listMigrations("tenant-beta", null, 10, "corr-33").size());
    }

    @Test
    void testCascadeDeleteRemovesUsageRecords() {
        ActionMigrationResponse created =
                service.createMigration(
                        "tenant-alpha",
                        "alice",
                        "corr-40",
                        new CreateActionMigrationRequest(
                                "idem-del-1",
                                "Cascade Test Migration",
                                SourceVendor.ADOBE_ACROBAT,
                                2,
                                Boolean.TRUE,
                                Boolean.TRUE,
                                Map.of("k", "v")));

        List<ActionMigrationUsageRecord> beforeDelete =
                service.listUsage("tenant-alpha", created.id(), 20);
        assertFalse(beforeDelete.isEmpty());

        service.deleteMigration("tenant-alpha", created.id());
        assertTrue(repository.listUsageByMigration(created.id(), "tenant-alpha", 20).isEmpty());
    }

    private void executeMigrationSql(Connection conn) throws Exception {
        String sql = loadMigrationSql();
        try (Statement stmt = conn.createStatement()) {
            for (String raw : sql.split(";")) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }
    }

    private String loadMigrationSql() throws IOException {
        try (InputStream in =
                Thread.currentThread()
                        .getContextClassLoader()
                        .getResourceAsStream(MIGRATION_SQL_PATH)) {
            if (in != null) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Path fallback = Path.of("src/main/resources/" + MIGRATION_SQL_PATH);
        if (Files.exists(fallback)) {
            return Files.readString(fallback, StandardCharsets.UTF_8);
        }
        return Files.readString(
                Path.of("/tmp/stirling-prod/app/core/src/main/resources/" + MIGRATION_SQL_PATH),
                StandardCharsets.UTF_8);
    }
}
