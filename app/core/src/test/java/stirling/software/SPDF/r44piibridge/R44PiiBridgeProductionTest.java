package stirling.software.SPDF.r44piibridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeException;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeRecord;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.BridgeStatus;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CreateBridgeRequest;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.CreateBridgeResult;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.DetectorProfile;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UpdateBridgeRequest;
import stirling.software.SPDF.r44piibridge.R44PiiBridgeModels.UsageLedgerEntry;

import tools.jackson.databind.ObjectMapper;

/** Comprehensive JUnit 5 production test suite against real embedded H2 2.4.240. */
class R44PiiBridgeProductionTest {

    private static final String MIGRATION_PATH =
            "src/main/resources/db/migration/V43_44__create_rj_stirling_pdf_pii_redaction_bridges_f44.sql";

    private JdbcDataSource dataSource;
    private Connection keepAliveConnection;
    private R44PiiBridgeRepository repository;
    private R44PiiBridgeService service;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r44pii_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        String ddl = loadMigrationSql();
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : ddl.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        ObjectMapper objectMapper = new ObjectMapper();
        repository = new R44PiiBridgeRepository(dataSource, objectMapper);
        service = new R44PiiBridgeService(repository, objectMapper, "test-hmac-secret-r44-key");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void test01_createBridgePersistsRecordDigestHmacAndUsageLedger() {
        CreateBridgeRequest req =
                new CreateBridgeRequest(
                        "ocr-job-001",
                        "HIPAA_SAFE_HARBOR",
                        92,
                        List.of("ssn", "medical_record_number"),
                        true,
                        "idem-001");

        CreateBridgeResult result =
                service.createBridge("tenant-a", "user-1", "idem-001", "corr-1", req);

        assertEquals(201, result.httpStatus());
        assertFalse(result.replayed());
        BridgeRecord bridge = result.bridge();
        assertNotNull(bridge.id());
        assertEquals("tenant-a", bridge.tenantId());
        assertEquals(DetectorProfile.HIPAA_SAFE_HARBOR, bridge.detectorProfile());
        assertEquals(92, bridge.confidenceThresholdPct());
        assertEquals(List.of("SSN", "MEDICAL_RECORD_NUMBER"), bridge.entityTypes());
        assertEquals(BridgeStatus.ACTIVE, bridge.status());
        assertEquals(1, bridge.version());
        assertEquals(64, bridge.payloadSha256().length());
        assertEquals(64, bridge.auditHmac().length());
        assertTrue(service.verifyAuditHmac(bridge));

        List<UsageLedgerEntry> usage = service.listUsage("tenant-a", bridge.id(), 20);
        assertEquals(1, usage.size());
        assertEquals("CREATE", usage.get(0).operation());
        assertEquals(201, usage.get(0).httpStatus());
    }

    @Test
    void test02_idempotencyReplayReturns200WithSameBridge() {
        CreateBridgeRequest req =
                new CreateBridgeRequest(
                        "ocr-job-002", "GDPR_PII", 85, List.of("EMAIL", "IBAN"), true, "idem-002");

        CreateBridgeResult first =
                service.createBridge("tenant-a", "user-1", "idem-002", "corr-2a", req);
        CreateBridgeResult replay =
                service.createBridge("tenant-a", "user-1", "idem-002", "corr-2b", req);

        assertEquals(201, first.httpStatus());
        assertEquals(200, replay.httpStatus());
        assertTrue(replay.replayed());
        assertEquals(first.bridge().id(), replay.bridge().id());
        assertEquals(first.bridge().payloadSha256(), replay.bridge().payloadSha256());

        List<UsageLedgerEntry> usage = service.listUsage("tenant-a", first.bridge().id(), 20);
        assertEquals(2, usage.size());
    }

    @Test
    void test03_idempotencyConflictOnDifferentPayloadThrows409() {
        CreateBridgeRequest firstReq =
                new CreateBridgeRequest(
                        "ocr-job-003", "PCI_DSS", 80, List.of("PAN"), true, "idem-003");
        CreateBridgeRequest conflictingReq =
                new CreateBridgeRequest(
                        "ocr-job-003", "PCI_DSS", 95, List.of("PAN", "CVV"), true, "idem-003");

        service.createBridge("tenant-a", "user-1", "idem-003", "corr-3a", firstReq);

        BridgeException ex =
                assertThrows(
                        BridgeException.class,
                        () ->
                                service.createBridge(
                                        "tenant-a",
                                        "user-1",
                                        "idem-003",
                                        "corr-3b",
                                        conflictingReq));
        assertEquals(409, ex.getHttpStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", ex.getErrorCode());
    }

    @Test
    void test04_validationRejectsOutOfRangeConfidenceAndEmptyEntityTypes() {
        CreateBridgeRequest lowConf =
                new CreateBridgeRequest(
                        "ocr-job-004", "CUSTOM", 49, List.of("NAME"), true, "idem-004a");
        BridgeException lowEx =
                assertThrows(
                        BridgeException.class,
                        () ->
                                service.createBridge(
                                        "tenant-a", "user-1", "idem-004a", "corr-4a", lowConf));
        assertEquals(400, lowEx.getHttpStatus());

        CreateBridgeRequest highConf =
                new CreateBridgeRequest(
                        "ocr-job-004", "CUSTOM", 101, List.of("NAME"), true, "idem-004b");
        BridgeException highEx =
                assertThrows(
                        BridgeException.class,
                        () ->
                                service.createBridge(
                                        "tenant-a", "user-1", "idem-004b", "corr-4b", highConf));
        assertEquals(400, highEx.getHttpStatus());

        CreateBridgeRequest emptyEntities =
                new CreateBridgeRequest("ocr-job-004", "CUSTOM", 75, List.of(), true, "idem-004c");
        BridgeException entityEx =
                assertThrows(
                        BridgeException.class,
                        () ->
                                service.createBridge(
                                        "tenant-a",
                                        "user-1",
                                        "idem-004c",
                                        "corr-4c",
                                        emptyEntities));
        assertEquals(400, entityEx.getHttpStatus());
    }

    @Test
    void test05_validationRejectsUnsupportedDetectorProfile() {
        CreateBridgeRequest badProfile =
                new CreateBridgeRequest(
                        "ocr-job-005", "UNKNOWN_PROFILE", 80, List.of("SSN"), true, "idem-005");
        BridgeException ex =
                assertThrows(
                        BridgeException.class,
                        () ->
                                service.createBridge(
                                        "tenant-a", "user-1", "idem-005", "corr-5", badProfile));
        assertEquals(400, ex.getHttpStatus());
        assertEquals("INVALID_DETECTOR_PROFILE", ex.getErrorCode());
    }

    @Test
    void test06_optimisticLockingUpdatesAndRejectsStaleVersion() {
        CreateBridgeRequest createReq =
                new CreateBridgeRequest(
                        "ocr-job-006", "HIPAA_SAFE_HARBOR", 85, List.of("SSN"), true, "idem-006");
        BridgeRecord created =
                service.createBridge("tenant-a", "user-1", "idem-006", "corr-6a", createReq)
                        .bridge();

        UpdateBridgeRequest validUpdate =
                new UpdateBridgeRequest(
                        "GDPR_PII", 90, List.of("SSN", "EMAIL"), false, "PAUSED", 1);
        BridgeRecord updated =
                service.updateBridge("tenant-a", "user-2", created.id(), "corr-6b", validUpdate);

        assertEquals(2, updated.version());
        assertEquals(DetectorProfile.GDPR_PII, updated.detectorProfile());
        assertEquals(90, updated.confidenceThresholdPct());
        assertEquals(BridgeStatus.PAUSED, updated.status());
        assertFalse(updated.autoRasterize());
        assertTrue(service.verifyAuditHmac(updated));

        UpdateBridgeRequest staleUpdate =
                new UpdateBridgeRequest(null, 95, null, null, "COMPLETED", 1);
        BridgeException ex =
                assertThrows(
                        BridgeException.class,
                        () ->
                                service.updateBridge(
                                        "tenant-a",
                                        "user-2",
                                        created.id(),
                                        "corr-6c",
                                        staleUpdate));
        assertEquals(409, ex.getHttpStatus());
        assertEquals("VERSION_CONFLICT", ex.getErrorCode());
    }

    @Test
    void test07_tenantIsolationPreventsCrossTenantAccess() {
        CreateBridgeRequest req =
                new CreateBridgeRequest(
                        "ocr-job-007", "PCI_DSS", 88, List.of("PAN"), true, "idem-007");
        BridgeRecord created =
                service.createBridge("tenant-a", "user-1", "idem-007", "corr-7a", req).bridge();

        BridgeException readEx =
                assertThrows(
                        BridgeException.class, () -> service.getBridge("tenant-b", created.id()));
        assertEquals(404, readEx.getHttpStatus());

        BridgeException deleteEx =
                assertThrows(
                        BridgeException.class,
                        () -> service.deleteBridge("tenant-b", "user-b", created.id(), "corr-7b"));
        assertEquals(404, deleteEx.getHttpStatus());

        assertTrue(service.listBridges("tenant-b", 10).isEmpty());
    }

    @Test
    void test08_sqlCheckConstraintsEnforcedOnH2() throws SQLException {
        String insertBadProfile =
                "INSERT INTO rj_stirling_pdf_pii_redaction_bridges_f44"
                        + " (id, tenant_id, idempotency_key, source_ocr_job_id, detector_profile,"
                        + " confidence_threshold_pct, entity_types_json, auto_rasterize,"
                        + " audit_hmac, status, payload_sha256, version, created_by, created_at,"
                        + " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Timestamp now = Timestamp.from(Instant.now());
        try (PreparedStatement ps = keepAliveConnection.prepareStatement(insertBadProfile)) {
            ps.setString(1, "bad-1");
            ps.setString(2, "tenant-a");
            ps.setString(3, "idem-bad-1");
            ps.setString(4, "ocr-bad-1");
            ps.setString(5, "NOT_ALLOWED");
            ps.setInt(6, 80);
            ps.setString(7, "[\"SSN\"]");
            ps.setBoolean(8, true);
            ps.setString(9, "hmac");
            ps.setString(10, "ACTIVE");
            ps.setString(11, "sha");
            ps.setInt(12, 1);
            ps.setString(13, "user-1");
            ps.setTimestamp(14, now);
            ps.setTimestamp(15, now);
            assertThrows(SQLException.class, ps::executeUpdate);
        }

        try (PreparedStatement ps = keepAliveConnection.prepareStatement(insertBadProfile)) {
            ps.setString(1, "bad-2");
            ps.setString(2, "tenant-a");
            ps.setString(3, "idem-bad-2");
            ps.setString(4, "ocr-bad-2");
            ps.setString(5, "PCI_DSS");
            ps.setInt(6, 40);
            ps.setString(7, "[\"PAN\"]");
            ps.setBoolean(8, true);
            ps.setString(9, "hmac");
            ps.setString(10, "ACTIVE");
            ps.setString(11, "sha");
            ps.setInt(12, 1);
            ps.setString(13, "user-1");
            ps.setTimestamp(14, now);
            ps.setTimestamp(15, now);
            assertThrows(SQLException.class, ps::executeUpdate);
        }
    }

    @Test
    void test09_deleteCascadesUsageLedgerEntries() throws SQLException {
        CreateBridgeRequest req =
                new CreateBridgeRequest(
                        "ocr-job-009", "GDPR_PII", 90, List.of("EMAIL"), true, "idem-009");
        BridgeRecord created =
                service.createBridge("tenant-a", "user-1", "idem-009", "corr-9a", req).bridge();

        assertEquals(1, countUsageRows(created.id()));

        service.deleteBridge("tenant-a", "user-1", created.id(), "corr-9b");

        assertEquals(0, countUsageRows(created.id()));
    }

    @Test
    void test10_circuitBreakerAndRateLimiterAndConstantTimeVerify() {
        for (int i = 0; i < 5; i++) {
            service.recordFailure("tenant-cb");
        }
        BridgeException cbEx =
                assertThrows(BridgeException.class, () -> service.listBridges("tenant-cb", 10));
        assertEquals(503, cbEx.getHttpStatus());
        assertEquals("CIRCUIT_OPEN", cbEx.getErrorCode());

        service.recordSuccess("tenant-cb");
        assertTrue(service.listBridges("tenant-cb", 10).isEmpty());

        R44PiiBridgeService tightLimiter =
                new R44PiiBridgeService(repository, new ObjectMapper(), "test-secret", 2.0, 0.001);
        assertTrue(tightLimiter.listBridges("tenant-rl", 10).isEmpty());
        assertTrue(tightLimiter.listBridges("tenant-rl", 10).isEmpty());
        BridgeException rlEx =
                assertThrows(
                        BridgeException.class, () -> tightLimiter.listBridges("tenant-rl", 10));
        assertEquals(429, rlEx.getHttpStatus());
        assertEquals("RATE_LIMITED", rlEx.getErrorCode());

        assertTrue(R44PiiBridgeService.constantTimeEquals("abc123", "abc123"));
        assertFalse(R44PiiBridgeService.constantTimeEquals("abc123", "abc124"));
    }

    private int countUsageRows(String bridgeId) throws SQLException {
        String sql =
                "SELECT COUNT(*) FROM rj_stirling_pdf_pii_redaction_usage_f44 WHERE bridge_id = ?";
        try (PreparedStatement ps = keepAliveConnection.prepareStatement(sql)) {
            ps.setString(1, bridgeId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    private static String loadMigrationSql() throws Exception {
        Path direct = Path.of(MIGRATION_PATH);
        if (Files.exists(direct)) {
            return Files.readString(direct, StandardCharsets.UTF_8);
        }
        Path absolute = Path.of("/tmp/stirling-prod/app/core").resolve(MIGRATION_PATH);
        return Files.readString(absolute, StandardCharsets.UTF_8);
    }
}
