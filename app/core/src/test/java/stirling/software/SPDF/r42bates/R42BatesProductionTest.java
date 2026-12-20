package stirling.software.SPDF.r42bates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r42bates.R42BatesModels.ApiErrorException;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesJobRecord;
import stirling.software.SPDF.r42bates.R42BatesModels.BatesUsageSummaryResponse;
import stirling.software.SPDF.r42bates.R42BatesModels.CreateBatesJobRequest;
import stirling.software.SPDF.r42bates.R42BatesModels.CreateBatesJobResult;
import stirling.software.SPDF.r42bates.R42BatesModels.UpdateBatesJobRequest;

import tools.jackson.databind.ObjectMapper;

/** Production integration tests for R43-F42 against embedded H2 2.4.240. */
class R42BatesProductionTest {

    private static final byte[] TEST_HMAC_KEY =
            "r42-bates-test-hmac-secret-key-32b".getBytes(StandardCharsets.UTF_8);

    private static final Path MIGRATION_PATH =
            Path.of(
                    "src/main/resources/db/migration/V43_42__create_rj_stirling_pdf_bates_jobs_f42.sql");

    private JdbcDataSource dataSource;
    private Connection keepAliveConnection;
    private ObjectMapper objectMapper;
    private R42BatesRepository repository;
    private R42BatesService service;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r42bates_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        String sql = Files.readString(MIGRATION_PATH, StandardCharsets.UTF_8);
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : sql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        objectMapper = new ObjectMapper();
        repository = new R42BatesRepository(dataSource);
        service = new R42BatesService(repository, objectMapper, TEST_HMAC_KEY, 60, 15.0);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void createListGetUpdateDeleteRoundTrip() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");

        CreateBatesJobResult created =
                service.createJob(
                        tenantA,
                        "idem-roundtrip-1",
                        new CreateBatesJobRequest(
                                null,
                                "MATTER-2026-001",
                                "ACME",
                                100L,
                                250,
                                6,
                                "BOTTOM_RIGHT",
                                true,
                                "QUEUED"));

        assertFalse(created.replayed());
        assertEquals("ACME-000349", created.record().endBatesLabel());
        assertEquals(1L, created.record().version());
        assertTrue(created.record().includeSlipSheets());
        assertNotNull(created.event());
        assertEquals("1.0", created.event().specversion());

        List<BatesJobRecord> listed = service.listJobs(tenantA, "QUEUED", 20, 0);
        assertEquals(1, listed.size());
        assertEquals(created.record().id(), listed.get(0).id());

        BatesJobRecord fetched = service.getJob(tenantA, created.record().id());
        assertEquals("ACME-000349", fetched.endBatesLabel());

        BatesJobRecord updated =
                service.updateJob(
                        tenantA,
                        fetched.id(),
                        new UpdateBatesJobRequest(
                                1L, null, null, null, 300, null, "TOP_LEFT", null, "STAMPED"));
        assertEquals(2L, updated.version());
        assertEquals("ACME-000399", updated.endBatesLabel());
        assertEquals("TOP_LEFT", updated.stampPosition());
        assertEquals("STAMPED", updated.status());

        service.deleteJob(tenantA, updated.id());
        assertTrue(service.listJobs(tenantA, null, 20, 0).isEmpty());
    }

    @Test
    void idempotencyReplayReturnsSameRecord() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");
        CreateBatesJobRequest req =
                new CreateBatesJobRequest(
                        null,
                        "MATTER-IDEM-1",
                        "LEX_DOC",
                        1L,
                        10,
                        4,
                        "BOTTOM_LEFT",
                        false,
                        "QUEUED");

        CreateBatesJobResult first = service.createJob(tenantA, "idem-replay-key", req);
        CreateBatesJobResult second = service.createJob(tenantA, "idem-replay-key", req);

        assertFalse(first.replayed());
        assertTrue(second.replayed());
        assertEquals(first.record().id(), second.record().id());
        assertEquals("LEX_DOC-0010", second.record().endBatesLabel());

        BatesUsageSummaryResponse usage = service.getUsage(tenantA, 20);
        assertEquals(2L, usage.totalOperations());
        assertEquals(1L, usage.operationsByType().get("CREATE"));
        assertEquals(1L, usage.operationsByType().get("REPLAY"));
    }

    @Test
    void idempotencyMismatchThrows409() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");
        service.createJob(
                tenantA,
                "idem-conflict-key",
                new CreateBatesJobRequest(
                        null, "MATTER-C1", "DEF_EX", 1L, 5, 4, "TOP_RIGHT", false, "QUEUED"));

        ApiErrorException ex =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createJob(
                                        tenantA,
                                        "idem-conflict-key",
                                        new CreateBatesJobRequest(
                                                null,
                                                "MATTER-C1",
                                                "DEF_EX",
                                                1L,
                                                20,
                                                4,
                                                "TOP_RIGHT",
                                                false,
                                                "QUEUED")));

        assertEquals(409, ex.getHttpStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", ex.getErrorCode());
    }

    @Test
    void optimisticLockingConflictThrows409() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");
        CreateBatesJobResult created =
                service.createJob(
                        tenantA,
                        "idem-optlock-1",
                        new CreateBatesJobRequest(
                                null,
                                "MATTER-LOCK",
                                "PLT",
                                50L,
                                100,
                                6,
                                "BOTTOM_RIGHT",
                                false,
                                "QUEUED"));

        service.updateJob(
                tenantA,
                created.record().id(),
                new UpdateBatesJobRequest(1L, null, null, null, null, null, null, null, "STAMPED"));

        ApiErrorException ex =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.updateJob(
                                        tenantA,
                                        created.record().id(),
                                        new UpdateBatesJobRequest(
                                                1L,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                "VERIFIED")));

        assertEquals(409, ex.getHttpStatus());
        assertEquals("VERSION_CONFLICT", ex.getErrorCode());
    }

    @Test
    void crossTenantIsolationPreventsReadUpdateDelete() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-a");
        PlatformAuthPrincipal tenantB = principal("tenant-b", "user-b");

        CreateBatesJobResult created =
                service.createJob(
                        tenantA,
                        "idem-iso-1",
                        new CreateBatesJobRequest(
                                null,
                                "MATTER-ISO",
                                "ISO01",
                                1L,
                                12,
                                5,
                                "BOTTOM_RIGHT",
                                true,
                                "QUEUED"));

        assertTrue(service.listJobs(tenantB, null, 20, 0).isEmpty());

        ApiErrorException getEx =
                assertThrows(
                        ApiErrorException.class,
                        () -> service.getJob(tenantB, created.record().id()));
        assertEquals(404, getEx.getHttpStatus());

        ApiErrorException patchEx =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.updateJob(
                                        tenantB,
                                        created.record().id(),
                                        new UpdateBatesJobRequest(
                                                1L, null, null, null, null, null, null, null,
                                                "REVOKED")));
        assertEquals(404, patchEx.getHttpStatus());

        ApiErrorException delEx =
                assertThrows(
                        ApiErrorException.class,
                        () -> service.deleteJob(tenantB, created.record().id()));
        assertEquals(404, delEx.getHttpStatus());
    }

    @Test
    void validationRejectsInvalidPrefixAndBounds() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");

        ApiErrorException badPrefix =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createJob(
                                        tenantA,
                                        "idem-val-1",
                                        new CreateBatesJobRequest(
                                                null,
                                                "M1",
                                                "bad-lowercase",
                                                1L,
                                                5,
                                                4,
                                                "BOTTOM_RIGHT",
                                                false,
                                                "QUEUED")));
        assertEquals(400, badPrefix.getHttpStatus());

        ApiErrorException badStart =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createJob(
                                        tenantA,
                                        "idem-val-2",
                                        new CreateBatesJobRequest(
                                                null,
                                                "M1",
                                                "GOOD",
                                                0L,
                                                5,
                                                4,
                                                "BOTTOM_RIGHT",
                                                false,
                                                "QUEUED")));
        assertEquals(400, badStart.getHttpStatus());

        ApiErrorException badPages =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createJob(
                                        tenantA,
                                        "idem-val-3",
                                        new CreateBatesJobRequest(
                                                null,
                                                "M1",
                                                "GOOD",
                                                1L,
                                                50001,
                                                4,
                                                "BOTTOM_RIGHT",
                                                false,
                                                "QUEUED")));
        assertEquals(400, badPages.getHttpStatus());

        ApiErrorException badPad =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createJob(
                                        tenantA,
                                        "idem-val-4",
                                        new CreateBatesJobRequest(
                                                null,
                                                "M1",
                                                "GOOD",
                                                1L,
                                                5,
                                                3,
                                                "BOTTOM_RIGHT",
                                                false,
                                                "QUEUED")));
        assertEquals(400, badPad.getHttpStatus());

        ApiErrorException badPos =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createJob(
                                        tenantA,
                                        "idem-val-5",
                                        new CreateBatesJobRequest(
                                                null, "M1", "GOOD", 1L, 5, 4, "CENTER", false,
                                                "QUEUED")));
        assertEquals(400, badPos.getHttpStatus());
    }

    @Test
    void usageLedgerTracksOperationsAndAggregates() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");

        CreateBatesJobResult r1 =
                service.createJob(
                        tenantA,
                        "idem-usage-1",
                        new CreateBatesJobRequest(
                                null,
                                "M-USAGE",
                                "USG",
                                1L,
                                100,
                                6,
                                "BOTTOM_RIGHT",
                                false,
                                "QUEUED"));
        service.updateJob(
                tenantA,
                r1.record().id(),
                new UpdateBatesJobRequest(1L, null, null, null, 150, null, null, true, "VERIFIED"));

        BatesUsageSummaryResponse summary = service.getUsage(tenantA, 20);
        assertEquals(2L, summary.totalOperations());
        assertEquals(250L, summary.totalPagesProcessed());
        assertEquals(1L, summary.operationsByType().get("CREATE"));
        assertEquals(1L, summary.operationsByType().get("UPDATE"));
        assertEquals(2, summary.recentEntries().size());
    }

    @Test
    void constantTimeCustodyHmacVerification() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "user-1");
        CreateBatesJobResult created =
                service.createJob(
                        tenantA,
                        "idem-hmac-1",
                        new CreateBatesJobRequest(
                                null, "M-HMAC", "SEC_99", 10L, 40, 8, "TOP_LEFT", true, "QUEUED"));

        BatesJobRecord record = created.record();
        assertTrue(service.verifyCustodyHmac(record, record.custodyHmac()));
        assertFalse(service.verifyCustodyHmac(record, record.custodyHmac() + "00"));
        assertFalse(service.verifyCustodyHmac(record, "tampered"));
    }

    @Test
    void rateLimiterEnforces429OnBurst() {
        R42BatesService limitedService =
                new R42BatesService(repository, objectMapper, TEST_HMAC_KEY, 2, 0.0);
        PlatformAuthPrincipal tenantA = principal("tenant-rl", "user-1");

        limitedService.listJobs(tenantA, null, 10, 0);
        limitedService.listJobs(tenantA, null, 10, 0);

        ApiErrorException ex =
                assertThrows(
                        ApiErrorException.class,
                        () -> limitedService.listJobs(tenantA, null, 10, 0));
        assertEquals(429, ex.getHttpStatus());
        assertEquals("RATE_LIMITED", ex.getErrorCode());
        assertTrue(ex.isRetryable());
    }

    @Test
    void circuitBreakerOpensAfterFiveFailuresAndReturns503() {
        R42BatesRepository failingRepo =
                new R42BatesRepository(dataSource) {
                    @Override
                    public Optional<BatesJobRecord> findById(String tenantId, String id) {
                        throw new IllegalStateException("Simulated database outage");
                    }
                };
        R42BatesService cbService =
                new R42BatesService(failingRepo, objectMapper, TEST_HMAC_KEY, 60, 15.0);
        PlatformAuthPrincipal tenantA = principal("tenant-cb", "user-1");

        for (int i = 0; i < 5; i++) {
            assertThrows(
                    IllegalStateException.class, () -> cbService.getJob(tenantA, "bates_missing"));
        }

        ApiErrorException ex =
                assertThrows(
                        ApiErrorException.class, () -> cbService.getJob(tenantA, "bates_missing"));
        assertEquals(503, ex.getHttpStatus());
        assertEquals("CIRCUIT_OPEN", ex.getErrorCode());
        assertTrue(ex.isRetryable());
    }

    private static PlatformAuthPrincipal principal(String tenantId, String principalId) {
        Instant now = Instant.now();
        return new PlatformAuthPrincipal(
                tenantId,
                principalId,
                Set.of("ADMIN"),
                "tok-" + UUID.randomUUID(),
                now,
                now.plusSeconds(3600),
                "BEARER",
                "corr-" + UUID.randomUUID());
    }
}
