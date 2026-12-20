package stirling.software.SPDF.r57xrefrepair;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.CreateXrefRepairRequest;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.R57XrefRepairException;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.RepairMode;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.RepairStatus;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UpdateXrefRepairRequest;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.UsageLedgerRecord;
import stirling.software.SPDF.r57xrefrepair.R57XrefRepairModels.XrefRepairRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production integration tests for R43-F57 against real embedded H2 2.4.240 executing the Flyway
 * migration script V43_57__create_rj_stirling_pdf_xref_repairs_f57.sql.
 */
class R57XrefRepairProductionTest {

    private static final String SAMPLE_SHA256 =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER_SHA256 =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final byte[] SIGNING_KEY =
            "r57-xref-repair-test-hmac-secret-key-32bytes!".getBytes(StandardCharsets.UTF_8);

    private Connection keepAliveConnection;
    private R57XrefRepairService service;
    private R57XrefRepairController controller;
    private PlatformTokenCodec tokenCodec;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:r57xref_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        keepAliveConnection = ds.getConnection();
        String ddl =
                Files.readString(
                        Path.of(
                                "src/main/resources/db/migration/V43_57__create_rj_stirling_pdf_xref_repairs_f57.sql"),
                        StandardCharsets.UTF_8);
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : ddl.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        ObjectMapper objectMapper = new ObjectMapper();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T05:00:00Z"), ZoneOffset.UTC);
        R57XrefRepairRepository repository = new R57XrefRepairRepository(ds);
        service = new R57XrefRepairService(repository, objectMapper, SIGNING_KEY, fixedClock);
        tokenCodec = new PlatformTokenCodec(SIGNING_KEY, objectMapper, fixedClock);
        PlatformAuthGuard authGuard = new PlatformAuthGuard(tokenCodec);
        controller = new R57XrefRepairController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void createAndReplayIdempotentlyAndVerifyHmac() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "user-1", Set.of("OPERATOR"), Duration.ofMinutes(15));
        MockHttpServletRequest req = authedRequest("tenant-alpha", token);
        CreateXrefRepairRequest body =
                new CreateXrefRepairRequest(SAMPLE_SHA256, "XREF_REBUILD", 142, true, "idem-key-1");

        ResponseEntity<?> firstResp = controller.createRepair(req, "idem-key-1", body);
        assertEquals(201, firstResp.getStatusCode().value());
        assertEquals("false", firstResp.getHeaders().getFirst("X-Idempotency-Replayed"));
        XrefRepairRecord created = (XrefRepairRecord) firstResp.getBody();
        assertEquals(RepairMode.XREF_REBUILD, created.repairMode());
        assertEquals(RepairStatus.QUEUED, created.status());
        assertEquals(142, created.recoveredObjectsCount());
        assertTrue(created.linearizeOutput());
        assertTrue(service.verifyRepairHmac(created));

        ResponseEntity<?> replayResp = controller.createRepair(req, "idem-key-1", body);
        assertEquals(200, replayResp.getStatusCode().value());
        assertEquals("true", replayResp.getHeaders().getFirst("X-Idempotency-Replayed"));
        XrefRepairRecord replayed = (XrefRepairRecord) replayResp.getBody();
        assertEquals(created.id(), replayed.id());

        CreateXrefRepairRequest conflictingBody =
                new CreateXrefRepairRequest(OTHER_SHA256, "DEEP_HEURISTIC", 9, false, "idem-key-1");
        ResponseEntity<?> conflictResp =
                controller.createRepair(req, "idem-key-1", conflictingBody);
        assertEquals(409, conflictResp.getStatusCode().value());
    }

    @Test
    void tenantIsolationAndAuthGuardFailClosed() {
        String alphaToken =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "user-a", Set.of("OPERATOR"), Duration.ofMinutes(15));
        String betaToken =
                tokenCodec.issueBearerToken(
                        "tenant-beta", "user-b", Set.of("OPERATOR"), Duration.ofMinutes(15));
        String viewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-alpha", "viewer-1", Set.of("VIEWER"), Duration.ofMinutes(15));

        MockHttpServletRequest unauth = new MockHttpServletRequest();
        assertEquals(
                401,
                controller
                        .createRepair(
                                unauth,
                                "k1",
                                new CreateXrefRepairRequest(
                                        SAMPLE_SHA256, "STREAM_RECOVER", 10, false, "k1"))
                        .getStatusCode()
                        .value());

        MockHttpServletRequest viewerReq = authedRequest("tenant-alpha", viewerToken);
        assertEquals(
                403,
                controller
                        .createRepair(
                                viewerReq,
                                "k2",
                                new CreateXrefRepairRequest(
                                        SAMPLE_SHA256, "STREAM_RECOVER", 10, false, "k2"))
                        .getStatusCode()
                        .value());

        MockHttpServletRequest alphaReq = authedRequest("tenant-alpha", alphaToken);
        XrefRepairRecord record =
                (XrefRepairRecord)
                        controller
                                .createRepair(
                                        alphaReq,
                                        "k-iso",
                                        new CreateXrefRepairRequest(
                                                SAMPLE_SHA256,
                                                "TRUNCATION_SALVAGE",
                                                25,
                                                false,
                                                "k-iso"))
                                .getBody();

        MockHttpServletRequest betaReq = authedRequest("tenant-beta", betaToken);
        ResponseEntity<?> crossTenantGet = controller.getRepair(betaReq, record.id());
        assertEquals(404, crossTenantGet.getStatusCode().value());

        MockHttpServletRequest mismatchedHeader = authedRequest("tenant-alpha", betaToken);
        assertEquals(
                403, controller.getRepair(mismatchedHeader, record.id()).getStatusCode().value());
    }

    @Test
    void optimisticLockingUpdateAndUsageLedgerCascadeDelete() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-ops", "op-1", Set.of("ADMIN"), Duration.ofMinutes(15));
        MockHttpServletRequest req = authedRequest("tenant-ops", token);

        XrefRepairRecord created =
                (XrefRepairRecord)
                        controller
                                .createRepair(
                                        req,
                                        "k-upd",
                                        new CreateXrefRepairRequest(
                                                SAMPLE_SHA256, "XREF_REBUILD", 5, false, "k-upd"))
                                .getBody();

        ResponseEntity<?> stalePatch =
                controller.updateRepair(
                        req,
                        created.id(),
                        "\"9\"",
                        new UpdateXrefRepairRequest(null, 50, true, "REPAIRED", 9));
        assertEquals(412, stalePatch.getStatusCode().value());

        ResponseEntity<?> goodPatch =
                controller.updateRepair(
                        req,
                        created.id(),
                        "\"1\"",
                        new UpdateXrefRepairRequest("DEEP_HEURISTIC", 50, true, "REPAIRED", 1));
        assertEquals(200, goodPatch.getStatusCode().value());
        XrefRepairRecord updated = (XrefRepairRecord) goodPatch.getBody();
        assertEquals(2, updated.version());
        assertEquals(RepairStatus.REPAIRED, updated.status());
        assertEquals(RepairMode.DEEP_HEURISTIC, updated.repairMode());
        assertEquals(50, updated.recoveredObjectsCount());
        assertTrue(service.verifyRepairHmac(updated));

        List<UsageLedgerRecord> usageBeforeDelete =
                service.listUsage("tenant-ops", created.id(), 50);
        assertEquals(2, usageBeforeDelete.size());

        ResponseEntity<?> delResp = controller.deleteRepair(req, created.id());
        assertEquals(204, delResp.getStatusCode().value());
        assertTrue(service.listUsage("tenant-ops", created.id(), 50).isEmpty());
    }

    @Test
    void rejectsInvalidRepairModeAndRecoveredObjectBounds() {
        R57XrefRepairException badMode =
                assertThrows(
                        R57XrefRepairException.class,
                        () ->
                                service.createRepair(
                                        "tenant-x",
                                        "u1",
                                        "k-bad-mode",
                                        new CreateXrefRepairRequest(
                                                SAMPLE_SHA256, "UNKNOWN_MODE", 1, false, null),
                                        "corr-1"));
        assertEquals(400, badMode.getHttpStatus());

        R57XrefRepairException badCount =
                assertThrows(
                        R57XrefRepairException.class,
                        () ->
                                service.createRepair(
                                        "tenant-x",
                                        "u1",
                                        "k-bad-count",
                                        new CreateXrefRepairRequest(
                                                SAMPLE_SHA256,
                                                "XREF_REBUILD",
                                                1_000_001,
                                                false,
                                                null),
                                        "corr-2"));
        assertEquals(400, badCount.getHttpStatus());
    }

    @Test
    void tamperedHmacFailsVerification() {
        XrefRepairRecord created =
                service.createRepair(
                                "tenant-sec",
                                "sec-1",
                                "k-hmac",
                                new CreateXrefRepairRequest(
                                        SAMPLE_SHA256, "STREAM_RECOVER", 77, true, "k-hmac"),
                                "corr-hmac")
                        .body();
        assertTrue(service.verifyRepairHmac(created));

        XrefRepairRecord tampered =
                new XrefRepairRecord(
                        created.id(),
                        created.tenantId(),
                        created.idempotencyKey(),
                        created.sourceDocSha256(),
                        created.repairMode(),
                        created.recoveredObjectsCount() + 1,
                        created.linearizeOutput(),
                        created.repairHmac(),
                        created.status(),
                        created.payloadSha256(),
                        created.version(),
                        created.createdBy(),
                        created.createdAt(),
                        created.updatedAt());
        assertFalse(service.verifyRepairHmac(tampered));
    }

    private static MockHttpServletRequest authedRequest(String tenantId, String bearerToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + bearerToken);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }
}
