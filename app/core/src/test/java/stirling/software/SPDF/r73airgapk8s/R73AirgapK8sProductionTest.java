package stirling.software.SPDF.r73airgapk8s;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.ApiErrorException;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.CreateHelmReleaseRequest;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.CreateHelmReleaseResult;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.HelmReleaseRecord;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.UpdateHelmReleaseRequest;
import stirling.software.SPDF.r73airgapk8s.R73AirgapK8sModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Production integration tests for R43-F73 backed by real embedded H2 2.4.240. */
class R73AirgapK8sProductionTest {

    private static final String MIGRATION_PATH =
            "src/main/resources/db/migration/V43_73__create_rj_stirling_pdf_airgap_helm_f73.sql";

    private Connection keepAliveConnection;
    private R73AirgapK8sRepository repository;
    private R73AirgapK8sService service;

    @BeforeEach
    void setUp() throws Exception {
        String dbUrl = "jdbc:h2:mem:r73k8s_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(dbUrl);
        ds.setUser("sa");
        ds.setPassword("");

        keepAliveConnection = ds.getConnection();
        String sql = loadMigrationSql();
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : sql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        repository = new R73AirgapK8sRepository(ds);
        service =
                new R73AirgapK8sService(
                        repository, new ObjectMapper(), "test-r73-sovereign-hmac-secret-2026");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void createAndGetReleasePersistsToH2WithManifestHmacAndUsageAudit() {
        PlatformAuthPrincipal principal = principal("tenant-alpha", "ops-1", "ADMIN");
        CreateHelmReleaseRequest req =
                new CreateHelmReleaseRequest(
                        "stirling-airgap",
                        "pdf-sovereign",
                        "oci://registry.internal.local/stirling/pdf:2.4",
                        3,
                        true,
                        true,
                        "DRAFT");

        CreateHelmReleaseResult created = service.createRelease(principal, "idem-create-1", req);
        assertFalse(created.replayed());
        HelmReleaseRecord record = created.record();
        assertNotNull(record.id());
        assertEquals("tenant-alpha", record.tenantId());
        assertEquals("DRAFT", record.status());
        assertEquals(1L, record.version());
        assertEquals(64, record.payloadSha256().length());
        assertEquals(64, record.manifestHmac().length());

        HelmReleaseRecord loaded = service.getRelease(principal, record.id());
        assertEquals(record.id(), loaded.id());
        assertEquals(record.manifestHmac(), loaded.manifestHmac());
        assertEquals(record.registryMirrorUri(), loaded.registryMirrorUri());

        UsageSummaryResponse usage = service.getUsage(principal, 20);
        assertEquals(1L, usage.totalOperations());
        assertEquals(3L, usage.totalReplicasRequested());
        assertEquals("CREATE", usage.events().get(0).operation());
    }

    @Test
    void idempotencyKeyReplaysMatchingPayloadAndRejectsDivergentPayload() {
        PlatformAuthPrincipal principal = principal("tenant-alpha", "ops-1", "OPERATOR");
        CreateHelmReleaseRequest req =
                new CreateHelmReleaseRequest(
                        "stirling-core",
                        "airgap-ns",
                        "https://mirror.corp.local/charts/stirling",
                        4,
                        true,
                        true,
                        "RENDERED");

        CreateHelmReleaseResult first = service.createRelease(principal, "idem-same-key", req);
        assertFalse(first.replayed());

        CreateHelmReleaseResult replay = service.createRelease(principal, "idem-same-key", req);
        assertTrue(replay.replayed());
        assertEquals(first.record().id(), replay.record().id());

        CreateHelmReleaseRequest conflicting =
                new CreateHelmReleaseRequest(
                        "stirling-core",
                        "airgap-ns",
                        "https://mirror.corp.local/charts/stirling",
                        8,
                        true,
                        true,
                        "RENDERED");
        ApiErrorException ex =
                assertThrows(
                        ApiErrorException.class,
                        () -> service.createRelease(principal, "idem-same-key", conflicting));
        assertEquals(409, ex.getHttpStatus());
        assertEquals("IDEMPOTENCY_PAYLOAD_MISMATCH", ex.getErrorCode());
    }

    @Test
    void updateEnforcesOptimisticLockingAndRecomputesHmac() {
        PlatformAuthPrincipal principal = principal("tenant-beta", "ops-2", "ADMIN");
        CreateHelmReleaseResult created =
                service.createRelease(
                        principal,
                        "idem-upd-1",
                        new CreateHelmReleaseRequest(
                                "stirling-prod",
                                "sovereign-a",
                                "oci://harbor.internal/pdf-suite",
                                2,
                                true,
                                true,
                                "DRAFT"));
        HelmReleaseRecord initial = created.record();

        HelmReleaseRecord updated =
                service.updateRelease(
                        principal,
                        initial.id(),
                        new UpdateHelmReleaseRequest(
                                null, null, null, 6, null, null, "VERIFIED", 1L));
        assertEquals(2L, updated.version());
        assertEquals(6, updated.replicaCount());
        assertEquals("VERIFIED", updated.status());
        assertNotEquals(initial.manifestHmac(), updated.manifestHmac());

        ApiErrorException conflict =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.updateRelease(
                                        principal,
                                        initial.id(),
                                        new UpdateHelmReleaseRequest(
                                                null, null, null, 9, null, null, "DEPLOYED", 1L)));
        assertEquals(409, conflict.getHttpStatus());
        assertEquals("VERSION_CONFLICT", conflict.getErrorCode());
    }

    @Test
    void tenantIsolationAndCascadeDeleteWorkAgainstH2() {
        PlatformAuthPrincipal tenantA = principal("tenant-a", "alice", "ADMIN");
        PlatformAuthPrincipal tenantB = principal("tenant-b", "bob", "ADMIN");

        HelmReleaseRecord created =
                service.createRelease(
                                tenantA,
                                "idem-del-1",
                                new CreateHelmReleaseRequest(
                                        "stirling-a",
                                        "ns-a",
                                        "https://registry.a.local/stirling",
                                        5,
                                        true,
                                        true,
                                        "DEPLOYED"))
                        .record();

        ApiErrorException crossTenant =
                assertThrows(
                        ApiErrorException.class, () -> service.getRelease(tenantB, created.id()));
        assertEquals(404, crossTenant.getHttpStatus());
        assertTrue(service.listReleases(tenantB, null, 50, 0).isEmpty());

        List<HelmReleaseRecord> aList = service.listReleases(tenantA, "DEPLOYED", 50, 0);
        assertEquals(1, aList.size());

        service.deleteRelease(tenantA, created.id());
        assertTrue(service.listReleases(tenantA, null, 50, 0).isEmpty());
        assertEquals(0L, service.getUsage(tenantA, 20).totalOperations());
    }

    @Test
    void validationRejectsOutOfRangeReplicasAndInvalidStatus() {
        PlatformAuthPrincipal principal = principal("tenant-val", "ops-val", "ADMIN");

        ApiErrorException lowReplicas =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createRelease(
                                        principal,
                                        "idem-bad-0",
                                        new CreateHelmReleaseRequest(
                                                "stirling-bad",
                                                "ns-bad",
                                                "oci://mirror.local/pdf",
                                                0,
                                                true,
                                                true,
                                                "DRAFT")));
        assertEquals(400, lowReplicas.getHttpStatus());

        ApiErrorException highReplicas =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createRelease(
                                        principal,
                                        "idem-bad-101",
                                        new CreateHelmReleaseRequest(
                                                "stirling-bad",
                                                "ns-bad",
                                                "oci://mirror.local/pdf",
                                                101,
                                                true,
                                                true,
                                                "DRAFT")));
        assertEquals(400, highReplicas.getHttpStatus());

        ApiErrorException badStatus =
                assertThrows(
                        ApiErrorException.class,
                        () ->
                                service.createRelease(
                                        principal,
                                        "idem-bad-status",
                                        new CreateHelmReleaseRequest(
                                                "stirling-bad",
                                                "ns-bad",
                                                "oci://mirror.local/pdf",
                                                2,
                                                true,
                                                true,
                                                "INVALID")));
        assertEquals(400, badStatus.getHttpStatus());
    }

    private static PlatformAuthPrincipal principal(String tenantId, String actorId, String role) {
        return new PlatformAuthPrincipal(
                tenantId,
                actorId,
                Set.of(role),
                "tok-" + UUID.randomUUID(),
                Instant.now(),
                Instant.now().plusSeconds(3600),
                "BEARER",
                "corr-" + UUID.randomUUID());
    }

    private static String loadMigrationSql() throws Exception {
        Path direct = Path.of(MIGRATION_PATH);
        if (Files.exists(direct)) {
            return Files.readString(direct, StandardCharsets.UTF_8);
        }
        Path absolute = Path.of("/tmp/stirling-prod/app/core").resolve(MIGRATION_PATH);
        if (Files.exists(absolute)) {
            return Files.readString(absolute, StandardCharsets.UTF_8);
        }
        throw new IllegalStateException("Migration SQL not found at " + MIGRATION_PATH);
    }
}
