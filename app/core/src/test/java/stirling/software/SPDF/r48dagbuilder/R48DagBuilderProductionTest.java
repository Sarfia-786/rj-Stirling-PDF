package stirling.software.SPDF.r48dagbuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.CreatePipelineDagRequest;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.PipelineDagRecord;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.PipelineEdge;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UpdatePipelineDagRequest;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R48DagBuilderProductionTest {

    private static final String TEST_SECRET =
            "r48-dag-builder-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R48DagBuilderRepository repository;
    private R48DagBuilderService service;
    private R48DagBuilderController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r48dag_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R48DagBuilderRepository(ds, objectMapper);
        service =
                new R48DagBuilderService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R48DagBuilderController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/pipeline-dag");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listPipelineDags(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createPipelineDag(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createPipelineDag(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        PipelineDagRecord created = (PipelineDagRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPipelineDag(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createPipelineDag(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-dag-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        PipelineDagRecord rec = (PipelineDagRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(List.of("ocr", "redact", "bates", "verapdf"), rec.topologicalOrder());
        assertEquals(64, rec.manifestHmac().length());

        ResponseEntity<?> r2 =
                controller.createPipelineDag(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-dag-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreatePipelineDagRequest mutated =
                new CreatePipelineDagRequest(
                        null,
                        "Different Pipeline",
                        "SYNC",
                        4,
                        List.of("ocr", "verapdf"),
                        List.of(new PipelineEdge("ocr", "verapdf")),
                        "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createPipelineDag(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-dag-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void kahnDagCycleAndUnknownEdgeRejectedWith400() {
        CreatePipelineDagRequest cyclic =
                new CreatePipelineDagRequest(
                        null,
                        "Cyclic Pipeline",
                        "ASYNC_WORKER",
                        8,
                        List.of("ocr", "redact", "bates"),
                        List.of(
                                new PipelineEdge("ocr", "redact"),
                                new PipelineEdge("redact", "bates"),
                                new PipelineEdge("bates", "ocr")),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPipelineDag(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-cyc",
                                cyclic)
                        .getStatusCode());

        CreatePipelineDagRequest dangling =
                new CreatePipelineDagRequest(
                        null,
                        "Dangling Edge Pipeline",
                        "SYNC",
                        4,
                        List.of("ocr"),
                        List.of(new PipelineEdge("ocr", "missing_node")),
                        "ACTIVE");
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createPipelineDag(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-dang",
                                dangling)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        PipelineDagRecord created =
                (PipelineDagRecord)
                        controller
                                .createPipelineDag(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updatePipelineDag(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdatePipelineDagRequest(
                                1L,
                                "Legal Archival DAG v2",
                                "STREAMING",
                                16,
                                null,
                                null,
                                "ACTIVE"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        PipelineDagRecord v2 = (PipelineDagRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("STREAMING", v2.executionMode());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updatePipelineDag(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdatePipelineDagRequest(
                                        1L, "Stale", null, null, null, null, null))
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
                        .deletePipelineDag(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getPipelineDag(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R48DagBuilderService tightSvc =
                new R48DagBuilderService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R48DagBuilderController tightCtrl = new R48DagBuilderController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listPipelineDags(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listPipelineDags(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listPipelineDags(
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
                        .listPipelineDags(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R48DagBuilderController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/visual-pdf-pipeline-dag-builder"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/pipeline-dag"));
    }

    private CreatePipelineDagRequest validReq() {
        return new CreatePipelineDagRequest(
                null,
                "Legal Discovery Pipeline",
                "ASYNC_WORKER",
                8,
                List.of("ocr", "redact", "bates", "verapdf"),
                List.of(
                        new PipelineEdge("ocr", "redact"),
                        new PipelineEdge("redact", "bates"),
                        new PipelineEdge("bates", "verapdf")),
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/pipeline-dag");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_48__create_rj_stirling_pdf_pipeline_dags_f48.sql";
        String sql;
        try (InputStream is = R48DagBuilderProductionTest.class.getResourceAsStream(path)) {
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
