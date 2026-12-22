package stirling.software.SPDF.zeroknowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.RamProcessRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.UpdateSessionStateRequest;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeRecord;
import stirling.software.SPDF.zeroknowledge.ZeroKnowledgeModels.ZeroKnowledgeTenantUsage;

import tools.jackson.databind.ObjectMapper;

class ZeroKnowledgeProductionTest {

    private static final String SAMPLE_PDF_B64 =
            Base64.getEncoder()
                    .encodeToString(
                            "%PDF-1.7\n1 0 obj<<>>endobj\n%%EOF"
                                    .getBytes(StandardCharsets.US_ASCII));

    private PlatformTokenCodec tokenCodec;
    private ZeroKnowledgeService service;
    private ZeroKnowledgeController controller;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec("r43-f07-prod-test-secret-key-32-bytes", mapper);
        PlatformAuthGuard guard = new PlatformAuthGuard(tokenCodec);
        ZeroKnowledgeRepository repo = new ZeroKnowledgeRepository(null);
        service = new ZeroKnowledgeService(repo, mapper);
        controller = new ZeroKnowledgeController(service, guard, mapper);
    }

    private MockHttpServletRequest authReq(String tenant, String user, Set<String> roles) {
        String token = tokenCodec.issueBearerToken(tenant, user, roles, Duration.ofMinutes(15));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    @Test
    void ramEncryptionCleanupSseAndOptimisticLifecycle() {
        MockHttpServletRequest opReq = authReq("tenant-zk-a", "alice", Set.of("OPERATOR"));
        RamProcessRequest procReq =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/zk", false, 0);

        ResponseEntity<Map<String, Object>> created =
                controller.processInRam(opReq, "idem-f07-001", procReq);
        assertEquals(201, created.getStatusCode().value());
        ZeroKnowledgeRecord rec = (ZeroKnowledgeRecord) created.getBody().get("session");
        assertNotNull(rec);
        assertEquals("ZEROIZED", rec.state());
        assertEquals("AES/GCM/NoPadding", rec.cipherAlgorithm());
        assertNotEquals(rec.plaintextSha256(), rec.ciphertextSha256());
        assertTrue(rec.zeroizedBytes() > 32L);
        assertEquals("DISABLED", rec.circuitState());
        assertEquals("NOT_CONFIGURED", rec.webhookStatus());
        assertEquals(0L, rec.backoffMs());

        // Idempotent replay + divergent conflict 409
        ResponseEntity<Map<String, Object>> replay =
                controller.processInRam(opReq, "idem-f07-001", procReq);
        assertEquals(rec.id(), ((ZeroKnowledgeRecord) replay.getBody().get("session")).id());

        RamProcessRequest divergent =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/other", false, 0);
        assertEquals(
                409,
                controller.processInRam(opReq, "idem-f07-001", divergent).getStatusCode().value());

        // Production requests cannot simulate dispatch outcomes or increment delivery counters.
        assertEquals(
                400,
                controller
                        .processInRam(
                                opReq,
                                "simulated",
                                new RamProcessRequest(
                                        SAMPLE_PDF_B64, "https://hooks.example.com/zk", true, 1))
                        .getStatusCode()
                        .value());
        assertEquals(0L, service.getUsage("tenant-zk-a").webhookDeliveriesQueued());
        assertEquals(0L, service.getUsage("tenant-zk-a").circuitBreakerTrips());

        // SSE stream carries eventType and auditChecksum
        ResponseEntity<byte[]> sse = controller.streamEvents(opReq, rec.id());
        assertEquals(200, sse.getStatusCode().value());
        String sseBody = new String(sse.getBody(), StandardCharsets.UTF_8);
        assertTrue(sseBody.contains(ZeroKnowledgeService.EVENT_TYPE));
        assertTrue(sseBody.contains(rec.auditChecksum()));

        // Optimistic lock update + stale version 409
        ResponseEntity<Map<String, Object>> updated =
                controller.updateState(
                        opReq, rec.id(), new UpdateSessionStateRequest(1L, "PURGED", "Confirmed"));
        assertEquals(200, updated.getStatusCode().value());
        assertEquals(2L, ((ZeroKnowledgeRecord) updated.getBody().get("session")).version());
        assertEquals(
                409,
                controller
                        .updateState(
                                opReq,
                                rec.id(),
                                new UpdateSessionStateRequest(1L, "ARCHIVED", "Stale"))
                        .getStatusCode()
                        .value());

        // Admin cascade delete without resurrection
        MockHttpServletRequest adminReq = authReq("tenant-zk-a", "root", Set.of("ADMIN"));
        assertEquals(200, controller.deleteSession(adminReq, rec.id()).getStatusCode().value());
        assertEquals(404, controller.getSession(opReq, rec.id()).getStatusCode().value());
    }

    @Test
    void localProcessingDoesNotClaimDeliveryOrQueueWork() {
        MockHttpServletRequest operator = authReq("tenant-zk-a", "alice", Set.of("OPERATOR"));
        var request =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/zk", false, 0);
        var response = controller.processInRam(operator, "no-delivery", request);
        assertEquals(201, response.getStatusCode().value());
        var session = (ZeroKnowledgeRecord) response.getBody().get("session");
        assertEquals("NOT_CONFIGURED", session.webhookStatus());
        assertEquals("DISABLED", session.circuitState());
        assertEquals(0L, session.backoffMs());
        assertEquals(
                400,
                controller
                        .updateState(
                                operator,
                                session.id(),
                                new UpdateSessionStateRequest(1L, "DELIVERED", "unverified"))
                        .getStatusCode()
                        .value());
        assertEquals(1L, service.getSession("tenant-zk-a", session.id()).orElseThrow().version());
        assertEquals(0L, service.getUsage("tenant-zk-a").webhookDeliveriesQueued());
    }

    @Test
    void rejectsOversizeBase64BeforeDecodingAndDoesNotReserveKey() {
        MockHttpServletRequest operator = authReq("tenant-zk-a", "alice", Set.of("OPERATOR"));
        String target = "https://hooks.example.com/zk";
        var response =
                controller.processInRam(
                        operator,
                        "retry-after-size",
                        new RamProcessRequest("A".repeat(14_000_000), target, false, 0));
        assertEquals(400, response.getStatusCode().value());
        assertTrue(service.listSessions("tenant-zk-a").isEmpty());
        assertEquals(
                201,
                controller
                        .processInRam(
                                operator,
                                "retry-after-size",
                                new RamProcessRequest(SAMPLE_PDF_B64, target, false, 0))
                        .getStatusCode()
                        .value());
    }

    @Test
    void migratedJdbcKeepsOnlyMetadataAcrossServiceInstances() throws Exception {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        database.setUser("sa");
        var migration = "/db/migration/V43_07__create_rj_stirling_pdf_core_f07_state_f07.sql";
        try (var connection = database.getConnection();
                var sql =
                        new InputStreamReader(
                                getClass().getResourceAsStream(migration), StandardCharsets.UTF_8);
                var statement = connection.createStatement()) {
            RunScript.execute(connection, sql);
            statement.execute("CREATE USER worker PASSWORD 'fixture'");
            for (String table :
                    Set.of(
                            "rj_stirling_pdf_core_f07_state_f07",
                            "rj_stirling_pdf_core_f07_audit_f07")) {
                statement.execute(
                        "GRANT SELECT, INSERT, UPDATE, DELETE ON " + table + " TO worker");
            }
        }
        var dataSource = new JdbcDataSource();
        dataSource.setURL(database.getURL().replace(";DB_CLOSE_DELAY=-1", ""));
        dataSource.setUser("worker");
        dataSource.setPassword("fixture");
        var beans = new StaticListableBeanFactory();
        beans.addBean("testDataSource", dataSource);
        var provider = beans.getBeanProvider(DataSource.class);
        var writer =
                new ZeroKnowledgeService(new ZeroKnowledgeRepository(provider), new ObjectMapper());
        var olderInput =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/zk", false, 0);
        var original = writer.processInRam("tenant-a", "shared-key", olderInput);

        var reader =
                new ZeroKnowledgeService(new ZeroKnowledgeRepository(provider), new ObjectMapper());
        var replay = reader.processInRam("tenant-a", "shared-key", olderInput);
        assertEquals(original.id(), replay.id());
        assertEquals(original.auditChecksum(), replay.auditChecksum());
        assertEquals(2, replay.auditTrail().size());
        assertEquals("NOT_CONFIGURED", replay.webhookStatus());
        assertTrue(reader.getSession("tenant-b", original.id()).isEmpty());
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement();
                var rows =
                        statement.executeQuery(
                                "SELECT * FROM rj_stirling_pdf_core_f07_state_f07")) {
            assertTrue(rows.next());
            for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                String value = rows.getString(i);
                assertFalse(
                        value != null
                                && (value.contains(SAMPLE_PDF_B64) || value.contains("%PDF-")));
            }
            assertFalse(rows.next());
        }
    }

    @Test
    void failClosedAuthTenantIsolationDegradedModeAndInputValidation() {
        // Spoofed headers without verified credential -> 401
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-User-Id", "attacker");
        spoofed.addHeader("X-Roles", "ADMIN");
        assertEquals(401, controller.listSessions(spoofed).getStatusCode().value());

        // Viewer forbidden from write/admin -> 403
        MockHttpServletRequest viewer = authReq("tenant-zk-a", "bob", Set.of("VIEWER"));
        RamProcessRequest req =
                new RamProcessRequest(SAMPLE_PDF_B64, "https://hooks.example.com/zk", false, 0);
        assertEquals(403, controller.processInRam(viewer, "idem-v1", req).getStatusCode().value());
        assertEquals(403, controller.setDegradedMode(viewer, true).getStatusCode().value());

        // Per-tenant degraded mode isolation
        MockHttpServletRequest adminA = authReq("tenant-zk-a", "admin-a", Set.of("ADMIN"));
        MockHttpServletRequest opA = authReq("tenant-zk-a", "op-a", Set.of("OPERATOR"));
        MockHttpServletRequest opB = authReq("tenant-zk-b", "op-b", Set.of("OPERATOR"));
        assertEquals(200, controller.setDegradedMode(adminA, true).getStatusCode().value());

        ZeroKnowledgeRecord recA =
                (ZeroKnowledgeRecord)
                        controller.processInRam(opA, "idem-deg", req).getBody().get("session");
        ZeroKnowledgeRecord recB =
                (ZeroKnowledgeRecord)
                        controller.processInRam(opB, "idem-deg", req).getBody().get("session");
        assertTrue(recA.degradedFallbackUsed());
        assertEquals("NOT_CONFIGURED", recA.webhookStatus());
        assertEquals("ZEROIZED_DEGRADED", recA.state());
        assertFalse(recB.degradedFallbackUsed());
        assertEquals("ZEROIZED", recB.state());

        // Cross-tenant isolation (404) & header mismatch (403)
        assertEquals(404, controller.getSession(opB, recA.id()).getStatusCode().value());
        MockHttpServletRequest mismatch = authReq("tenant-zk-a", "op-a", Set.of("OPERATOR"));
        mismatch.addHeader("X-Tenant-Id", "tenant-zk-b");
        assertEquals(403, controller.getSession(mismatch, recA.id()).getStatusCode().value());

        // Invalid URL & invalid PDF -> 400
        assertEquals(
                400,
                controller
                        .processInRam(
                                opA,
                                "idem-bad-url",
                                new RamProcessRequest(SAMPLE_PDF_B64, "ftp://bad", false, 0))
                        .getStatusCode()
                        .value());
        assertEquals(
                400,
                controller
                        .processInRam(
                                opA,
                                "idem-bad-pdf",
                                new RamProcessRequest(
                                        Base64.getEncoder()
                                                .encodeToString(
                                                        "TEXT".getBytes(StandardCharsets.UTF_8)),
                                        "https://ok.example.com",
                                        false,
                                        0))
                        .getStatusCode()
                        .value());

        ZeroKnowledgeTenantUsage usage =
                (ZeroKnowledgeTenantUsage) controller.getUsage(opA).getBody().get("usage");
        assertNotNull(usage);
        assertEquals(1L, usage.totalSessionsProcessed());
        assertTrue(usage.degradedModeActive());
    }
}
