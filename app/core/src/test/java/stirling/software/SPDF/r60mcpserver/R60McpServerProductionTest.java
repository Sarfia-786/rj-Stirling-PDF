package stirling.software.SPDF.r60mcpserver;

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
import java.util.Map;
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
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.CreateMcpToolRequest;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.McpToolRecord;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.ToolStatus;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.TransportMode;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.UpdateMcpToolRequest;

import tools.jackson.databind.ObjectMapper;

class R60McpServerProductionTest {

    private static final String TEST_SECRET =
            "r60-mcp-server-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R60McpServerRepository repository;
    private R60McpServerService service;
    private R60McpServerController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r60mcp_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R60McpServerRepository(ds);
        service =
                new R60McpServerService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R60McpServerController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/mcp-server");
        assertEquals(
                HttpStatus.UNAUTHORIZED, controller.listTools(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createTool(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createTool(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        McpToolRecord created = (McpToolRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTool(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createTool(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-mcp-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        assertEquals("false", r1.getHeaders().getFirst("X-Idempotency-Replayed"));

        ResponseEntity<?> r2 =
                controller.createTool(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-mcp-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateMcpToolRequest mutated =
                new CreateMcpToolRequest("pdf_split_pages", "SSE_HTTP", 500, false, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createTool(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-mcp-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsOutOfRangePagesBadTransportAndMissingIdempotencyKey() {
        CreateMcpToolRequest zeroPages =
                new CreateMcpToolRequest("pdf_merge", "STDIO", 0, false, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTool(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-z",
                                zeroPages)
                        .getStatusCode());

        CreateMcpToolRequest tooManyPages =
                new CreateMcpToolRequest("pdf_merge", "STDIO", 5001, false, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTool(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-5001",
                                tooManyPages)
                        .getStatusCode());

        CreateMcpToolRequest badTransport =
                new CreateMcpToolRequest("pdf_merge", "WEBSOCKET", 100, false, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTool(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bt",
                                badTransport)
                        .getStatusCode());

        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTool(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                null,
                                validReq())
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchRecomputesHmacAndTracksUsage() {
        McpToolRecord created =
                (McpToolRecord)
                        controller
                                .createTool(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);
        assertEquals(ToolStatus.ENABLED, created.status());
        assertEquals(TransportMode.STREAMABLE_HTTP, created.transportMode());

        ResponseEntity<?> patched =
                controller.updateTool(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateMcpToolRequest(
                                "pdf_redact_sandbox", "SSE_HTTP", 250, true, "SANDBOX_ONLY", 1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        McpToolRecord v2 = (McpToolRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());
        assertEquals(ToolStatus.SANDBOX_ONLY, v2.status());
        assertEquals(TransportMode.SSE_HTTP, v2.transportMode());
        assertNotEquals(created.manifestHmac(), v2.manifestHmac());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateTool(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateMcpToolRequest("stale", null, null, null, null, 1))
                        .getStatusCode());

        ResponseEntity<?> usageResp =
                controller.getUsage(
                        authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id(), 10);
        assertEquals(HttpStatus.OK, usageResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageResp.getBody();
        assertNotNull(usageBody);
        assertEquals(2, usageBody.get("count"));
    }

    @Test
    void deleteCascadesUsageAndReturnsNotFoundAfterRemoval() {
        McpToolRecord created =
                (McpToolRecord)
                        controller
                                .createTool(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-del",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteTool(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTool(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());

        ResponseEntity<?> usageResp =
                controller.getUsage(
                        authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id(), 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> usageBody = (Map<String, Object>) usageResp.getBody();
        assertNotNull(usageBody);
        assertEquals(0, usageBody.get("count"));
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R60McpServerService tightSvc =
                new R60McpServerService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R60McpServerController tightCtrl = new R60McpServerController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTools(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTools(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listTools(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listTools(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R60McpServerController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/mcp-server-for-agentic-pdf-ops"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/mcp-server"));
    }

    private CreateMcpToolRequest validReq() {
        return new CreateMcpToolRequest("pdf_merge_docs", "STREAMABLE_HTTP", 1000, true, null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/mcp-server");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_60__create_rj_stirling_pdf_mcp_tools_f60.sql";
        String sql;
        try (InputStream is = R60McpServerProductionTest.class.getResourceAsStream(path)) {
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
