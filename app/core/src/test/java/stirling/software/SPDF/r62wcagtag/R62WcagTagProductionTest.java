package stirling.software.SPDF.r62wcagtag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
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
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.CreateWcagTreeRequest;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.UpdateWcagTreeRequest;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.ValidateWcagTreeRequest;
import stirling.software.SPDF.r62wcagtag.R62WcagTagModels.WcagTreeRecord;

import tools.jackson.databind.ObjectMapper;

class R62WcagTagProductionTest {

    private static final String TEST_SECRET =
            "r62-wcag-tag-tree-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R62WcagTagRepository repository;
    private R62WcagTagService service;
    private R62WcagTagController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r62wcag_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R62WcagTagRepository(ds);
        service =
                new R62WcagTagService(
                        repository, objectMapper, TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        controller = new R62WcagTagController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/wcag-tag-tree");
        assertEquals(
                HttpStatus.UNAUTHORIZED, controller.listTrees(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createTree(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createTree(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        WcagTreeRecord created = (WcagTreeRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTree(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createTree(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-wc-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createTree(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-wc-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateWcagTreeRequest mutated =
                new CreateWcagTreeRequest("Other Tree", "PDF_UA_2", "fr-FR", 500, false, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createTree(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-wc-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidLevelAndNodeCount() {
        CreateWcagTreeRequest badLvl =
                new CreateWcagTreeRequest("Bad Level", "WCAG_10", "en-US", 100, true, null);
        assertTrue(
                controller
                        .createTree(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bl",
                                badLvl)
                        .getStatusCode()
                        .is4xxClientError());

        CreateWcagTreeRequest badNodes =
                new CreateWcagTreeRequest("Bad Nodes", "WCAG_21_AA", "en-US", 0, true, null);
        assertTrue(
                controller
                        .createTree(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bn",
                                badNodes)
                        .getStatusCode()
                        .is4xxClientError());
    }

    @Test
    void optimisticLockingPatchValidateUsageAndDeleteLifecycle() {
        WcagTreeRecord created =
                (WcagTreeRecord)
                        controller
                                .createTree(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateTree(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateWcagTreeRequest(
                                "Public Report WCAG AAA",
                                "WCAG_21_AAA",
                                "en-US",
                                420,
                                true,
                                "DRAFT",
                                1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        WcagTreeRecord v2 = (WcagTreeRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateTree(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateWcagTreeRequest("Stale", null, null, null, null, null, 1))
                        .getStatusCode());

        assertEquals(
                HttpStatus.OK,
                controller
                        .validateTree(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new ValidateWcagTreeRequest(true, true, true, "en-US"))
                        .getStatusCode());

        assertEquals(
                HttpStatus.OK,
                controller
                        .getUsage(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id(),
                                10)
                        .getStatusCode());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteTree(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTree(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void sseAndDualRoutesVerified() {
        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R62WcagTagController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/accessibility-tag-tree-editor-wcag"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/wcag-tag-tree"));
    }

    private CreateWcagTreeRequest validReq() {
        return new CreateWcagTreeRequest(
                "Annual Public Report Tag Tree", "WCAG_21_AA", "en-US", 350, true, null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/wcag-tag-tree");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_62__create_rj_stirling_pdf_wcag_trees_f62.sql";
        String sql;
        try (InputStream is = R62WcagTagProductionTest.class.getResourceAsStream(path)) {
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
