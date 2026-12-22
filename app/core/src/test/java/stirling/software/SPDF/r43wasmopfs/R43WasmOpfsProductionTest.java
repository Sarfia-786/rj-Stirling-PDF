package stirling.software.SPDF.r43wasmopfs;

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
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.CreateWasmOpfsPolicyRequest;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UpdateWasmOpfsPolicyRequest;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.UsageSummaryResponse;
import stirling.software.SPDF.r43wasmopfs.R43WasmOpfsModels.WasmOpfsPolicyRecord;

import tools.jackson.databind.ObjectMapper;

class R43WasmOpfsProductionTest {

    private static final String TEST_SECRET =
            "r43-wasm-opfs-production-test-hmac-secret-at-least-32-chars";
    private static final String VALID_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R43WasmOpfsRepository repository;
    private R43WasmOpfsService service;
    private R43WasmOpfsController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(
                "jdbc:h2:mem:r43wasm_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        keepAliveConnection = dataSource.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R43WasmOpfsRepository(dataSource, objectMapper);
        service =
                new R43WasmOpfsService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R43WasmOpfsController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authAndTenantIsolationEnforced() {
        MockHttpServletRequest unauth =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/wasm-opfs");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listPolicies(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createPolicy(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        WasmOpfsPolicyRecord created = (WasmOpfsPolicyRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPolicy(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createReadUpdateDeleteLifecycle() {
        RequestMapping mapping = R43WasmOpfsController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = List.of(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/browser-wasm-opfs-zero-upload-mode"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/wasm-opfs"));

        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-crud", "op-1", Set.of("OPERATOR")),
                        "idem-crud-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        assertEquals("no-store", createdResp.getHeaders().getCacheControl());
        assertEquals("\"1\"", createdResp.getHeaders().getETag());
        WasmOpfsPolicyRecord created = (WasmOpfsPolicyRecord) createdResp.getBody();
        assertNotNull(created);

        ResponseEntity<?> fetchedResp =
                controller.getPolicy(
                        authed("GET", "tenant-crud", "viewer-1", Set.of("VIEWER")), created.id());
        assertEquals(HttpStatus.OK, fetchedResp.getStatusCode());
        assertEquals("no-store", fetchedResp.getHeaders().getCacheControl());

        UpdateWasmOpfsPolicyRequest patch =
                new UpdateWasmOpfsPolicyRequest(
                        1L,
                        "Updated Strict WASM Policy",
                        null,
                        1024,
                        "SANDBOX_WORKER",
                        true,
                        List.of("MERGE", "SPLIT", "REDACT"),
                        "PAUSED");
        ResponseEntity<?> updatedResp =
                controller.updatePolicy(
                        authed("PATCH", "tenant-crud", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        patch);
        assertEquals(HttpStatus.OK, updatedResp.getStatusCode());
        assertEquals("\"2\"", updatedResp.getHeaders().getETag());
        WasmOpfsPolicyRecord updated = (WasmOpfsPolicyRecord) updatedResp.getBody();
        assertNotNull(updated);
        assertEquals(1024, updated.opfsQuotaMb());
        assertEquals("SANDBOX_WORKER", updated.isolationMode());
        assertEquals("PAUSED", updated.status());
        assertEquals(2L, updated.version());

        ResponseEntity<?> deleteResp =
                controller.deletePolicy(
                        authed("DELETE", "tenant-crud", "op-1", Set.of("OPERATOR")), created.id());
        assertEquals(HttpStatus.NO_CONTENT, deleteResp.getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPolicy(
                                authed("GET", "tenant-crud", "op-1", Set.of("OPERATOR")),
                                created.id())
                        .getStatusCode());
    }

    @Test
    void idempotencyReplayAndMismatch() {
        ResponseEntity<?> first =
                controller.createPolicy(
                        authed("POST", "tenant-idem", "op-1", Set.of("OPERATOR")),
                        "idem-key-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, first.getStatusCode());
        assertEquals("false", first.getHeaders().getFirst("X-Idempotency-Replayed"));

        ResponseEntity<?> replay =
                controller.createPolicy(
                        authed("POST", "tenant-idem", "op-1", Set.of("OPERATOR")),
                        "idem-key-1",
                        validReq());
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotency-Replayed"));
        assertEquals(
                ((WasmOpfsPolicyRecord) first.getBody()).id(),
                ((WasmOpfsPolicyRecord) replay.getBody()).id());

        CreateWasmOpfsPolicyRequest mutated =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Different Policy Name",
                        VALID_SHA256,
                        512,
                        "COOP_COEP_STRICT",
                        true,
                        List.of("MERGE"),
                        "ACTIVE");
        ResponseEntity<?> mismatch =
                controller.createPolicy(
                        authed("POST", "tenant-idem", "op-1", Set.of("OPERATOR")),
                        "idem-key-1",
                        mutated);
        assertEquals(HttpStatus.CONFLICT, mismatch.getStatusCode());
    }

    @Test
    void optimisticLockingConflictRejected() {
        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-lock", "op-1", Set.of("OPERATOR")),
                        "idem-lock-1",
                        validReq());
        WasmOpfsPolicyRecord created = (WasmOpfsPolicyRecord) createdResp.getBody();
        assertNotNull(created);

        UpdateWasmOpfsPolicyRequest stalePatch =
                new UpdateWasmOpfsPolicyRequest(99L, null, null, 256, null, null, null, "PAUSED");
        ResponseEntity<?> conflictResp =
                controller.updatePolicy(
                        authed("PATCH", "tenant-lock", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        stalePatch);
        assertEquals(HttpStatus.CONFLICT, conflictResp.getStatusCode());
    }

    @Test
    void invalidWasmSha256Rejected() {
        CreateWasmOpfsPolicyRequest shortHash =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Bad Hash Policy",
                        "abcd1234",
                        256,
                        "COOP_COEP_STRICT",
                        true,
                        List.of("MERGE"),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPolicy(
                                authed("POST", "tenant-val", "op-1", Set.of("OPERATOR")),
                                "idem-bad-sha-1",
                                shortHash)
                        .getStatusCode());

        CreateWasmOpfsPolicyRequest nonHex =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Non Hex Policy",
                        "z".repeat(64),
                        256,
                        "COOP_COEP_STRICT",
                        true,
                        List.of("MERGE"),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPolicy(
                                authed("POST", "tenant-val", "op-1", Set.of("OPERATOR")),
                                "idem-bad-sha-2",
                                nonHex)
                        .getStatusCode());
    }

    @Test
    void quotaAndIsolationModeValidation() {
        CreateWasmOpfsPolicyRequest tooSmall =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Small Quota",
                        VALID_SHA256,
                        16,
                        "COOP_COEP_STRICT",
                        true,
                        List.of("MERGE"),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPolicy(
                                authed("POST", "tenant-q", "op-1", Set.of("OPERATOR")),
                                "idem-q-1",
                                tooSmall)
                        .getStatusCode());

        CreateWasmOpfsPolicyRequest tooLarge =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Large Quota",
                        VALID_SHA256,
                        8192,
                        "COOP_COEP_STRICT",
                        true,
                        List.of("MERGE"),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPolicy(
                                authed("POST", "tenant-q", "op-1", Set.of("OPERATOR")),
                                "idem-q-2",
                                tooLarge)
                        .getStatusCode());

        CreateWasmOpfsPolicyRequest badMode =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Bad Mode",
                        VALID_SHA256,
                        256,
                        "UNSANDBOXED",
                        true,
                        List.of("MERGE"),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPolicy(
                                authed("POST", "tenant-q", "op-1", Set.of("OPERATOR")),
                                "idem-q-3",
                                badMode)
                        .getStatusCode());

        CreateWasmOpfsPolicyRequest emptyOps =
                new CreateWasmOpfsPolicyRequest(
                        null,
                        "Empty Ops",
                        VALID_SHA256,
                        256,
                        "COOP_COEP_STRICT",
                        true,
                        List.of(),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPolicy(
                                authed("POST", "tenant-q", "op-1", Set.of("OPERATOR")),
                                "idem-q-4",
                                emptyOps)
                        .getStatusCode());
    }

    @Test
    void hmacVerificationDetectsTampering() {
        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-hmac", "op-1", Set.of("OPERATOR")),
                        "idem-hmac-1",
                        validReq());
        WasmOpfsPolicyRecord created = (WasmOpfsPolicyRecord) createdResp.getBody();
        assertNotNull(created);
        assertTrue(service.verifyPolicyHmac(created));

        WasmOpfsPolicyRecord tampered =
                new WasmOpfsPolicyRecord(
                        created.id(),
                        created.tenantId(),
                        created.idempotencyKey(),
                        created.policyName(),
                        created.wasmModuleSha256(),
                        created.opfsQuotaMb() + 1,
                        created.isolationMode(),
                        created.zeroUploadEnforced(),
                        created.allowedOps(),
                        created.policyHmac(),
                        created.status(),
                        created.payloadSha256(),
                        created.version(),
                        created.createdBy(),
                        created.createdAt(),
                        created.updatedAt());
        assertFalse(service.verifyPolicyHmac(tampered));
    }

    @Test
    void usageLedgerAndSseStreamAvailable() {
        ResponseEntity<?> createdResp =
                controller.createPolicy(
                        authed("POST", "tenant-usage", "op-1", Set.of("OPERATOR")),
                        "idem-usage-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        controller.createPolicy(
                authed("POST", "tenant-usage", "op-1", Set.of("OPERATOR")),
                "idem-usage-1",
                validReq());

        ResponseEntity<?> usageResp =
                controller.getUsage(
                        authed("GET", "tenant-usage", "viewer-1", Set.of("VIEWER")), 10);
        assertEquals(HttpStatus.OK, usageResp.getStatusCode());
        UsageSummaryResponse summary = (UsageSummaryResponse) usageResp.getBody();
        assertNotNull(summary);
        assertEquals(2L, summary.totalOperations());
        assertEquals(1L, summary.operationsByType().get("CREATE"));
        assertEquals(1L, summary.operationsByType().get("CREATE_REPLAY"));

        SseEmitter emitter =
                controller.streamEvents(
                        authed("GET", "tenant-usage", "viewer-1", Set.of("VIEWER")));
        assertNotNull(emitter);
    }

    @Test
    void rateLimiterReturns429WhenExhausted() {
        R43WasmOpfsService tightService =
                new R43WasmOpfsService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        1,
                        Duration.ofMinutes(1));
        R43WasmOpfsController tightController = new R43WasmOpfsController(tightService, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightController
                        .listPolicies(
                                authed("GET", "tenant-rl", "viewer-1", Set.of("VIEWER")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightController
                        .listPolicies(
                                authed("GET", "tenant-rl", "viewer-1", Set.of("VIEWER")),
                                null,
                                null,
                                null)
                        .getStatusCode());
    }

    @Test
    void circuitBreakerOpensAfterFiveFailures() {
        for (int i = 0; i < 5; i++) {
            service.recordFailure("tenant-cb");
        }
        ResponseEntity<?> resp =
                controller.listPolicies(
                        authed("GET", "tenant-cb", "viewer-1", Set.of("VIEWER")), null, null, null);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.getStatusCode());
    }

    private CreateWasmOpfsPolicyRequest validReq() {
        return new CreateWasmOpfsPolicyRequest(
                null,
                "Strict Zero-Upload Policy",
                VALID_SHA256,
                512,
                "COOP_COEP_STRICT",
                true,
                List.of("MERGE", "SPLIT"),
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/wasm-opfs");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_43__create_rj_stirling_pdf_wasm_opfs_policies_f43.sql";
        String sql;
        try (InputStream in = R43WasmOpfsProductionTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "Migration resource not found: " + path);
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                cleaned.append(line).append('\n');
            }
        }
        try (Statement stmt = conn.createStatement()) {
            for (String raw : cleaned.toString().split(";")) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }
    }
}
