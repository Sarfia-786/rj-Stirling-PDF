package stirling.software.SPDF.r56rebac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.Arrays;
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
import stirling.software.SPDF.r56rebac.R56RebacModels.CreateRebacTupleRequest;
import stirling.software.SPDF.r56rebac.R56RebacModels.RebacTupleRecord;
import stirling.software.SPDF.r56rebac.R56RebacModels.UpdateRebacTupleRequest;
import stirling.software.SPDF.r56rebac.R56RebacModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R56RebacProductionTest {

    private static final String TEST_SECRET =
            "r56-rebac-workspace-production-test-hmac-secret-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R56RebacRepository repository;
    private R56RebacService service;
    private R56RebacController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r56rebac_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R56RebacRepository(ds);
        service =
                new R56RebacService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R56RebacController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/rebac-workspace");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listTuples(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createTuple(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createTuple(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        RebacTupleRecord created = (RebacTupleRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTuple(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createTuple(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-reb-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        RebacTupleRecord rec = (RebacTupleRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.auditChainHmac().length());

        ResponseEntity<?> r2 =
                controller.createTuple(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-reb-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateRebacTupleRequest mutated =
                new CreateRebacTupleRequest(
                        null, "DOCUMENT", "doc-999", "VIEWER", "user:alice", "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createTuple(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-reb-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidNamespaceAndRelation() {
        CreateRebacTupleRequest badNs =
                new CreateRebacTupleRequest(
                        null, "INVALID_NS", "doc-1", "EDITOR", "user:bob", "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createTuple(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bns",
                                badNs)
                        .getStatusCode());

        CreateRebacTupleRequest badRel =
                new CreateRebacTupleRequest(
                        null, "DOCUMENT", "doc-1", "SUPERROOT", "user:bob", "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createTuple(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-brel",
                                badRel)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchAuditChainUsageAndDeleteLifecycle() {
        RebacTupleRecord created =
                (RebacTupleRecord)
                        controller
                                .createTuple(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateTuple(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateRebacTupleRequest(1L, "OWNER", "ACTIVE"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        RebacTupleRecord v2 = (RebacTupleRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertNotEquals(created.auditChainHmac(), v2.auditChainHmac());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateTuple(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateRebacTupleRequest(1L, "VIEWER", null))
                        .getStatusCode());

        UsageSummaryResponse usage =
                (UsageSummaryResponse)
                        controller
                                .getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), 10)
                                .getBody();
        assertNotNull(usage);
        assertEquals(2L, usage.totalOperations());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteTuple(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTuple(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R56RebacService tightSvc =
                new R56RebacService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R56RebacController tightCtrl = new R56RebacController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTuples(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTuples(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listTuples(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordCircuitFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listTuples(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R56RebacController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r22-rebac-workspace-audit-trail"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/rebac-workspace"));
    }

    private CreateRebacTupleRequest validReq() {
        return new CreateRebacTupleRequest(
                null, "WORKSPACE", "ws-legal-2026", "EDITOR", "group:counsel", "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/rebac-workspace");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_56__create_rj_stirling_pdf_rebac_tuples_f56.sql";
        String sql;
        try (InputStream is = R56RebacProductionTest.class.getResourceAsStream(path)) {
            assertNotNull(is, "Migration not found: " + path);
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                cleaned.append(line).append('\n');
            }
        }
        try (Statement st = conn.createStatement()) {
            for (String stmt : cleaned.toString().split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }
}
