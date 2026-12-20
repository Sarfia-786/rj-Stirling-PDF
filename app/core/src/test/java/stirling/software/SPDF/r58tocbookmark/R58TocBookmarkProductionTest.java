package stirling.software.SPDF.r58tocbookmark;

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
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.BookmarkStatus;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.CreateTocBookmarkRequest;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.TocBookmarkRecord;
import stirling.software.SPDF.r58tocbookmark.R58TocBookmarkModels.UpdateTocBookmarkRequest;

import tools.jackson.databind.ObjectMapper;

class R58TocBookmarkProductionTest {

    private static final String TEST_SECRET =
            "r58-toc-bookmark-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R58TocBookmarkRepository repository;
    private R58TocBookmarkService service;
    private R58TocBookmarkController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r58toc_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R58TocBookmarkRepository(ds);
        service =
                new R58TocBookmarkService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R58TocBookmarkController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/toc-bookmark");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listBookmarks(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createBookmark(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createBookmark(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        TocBookmarkRecord created = (TocBookmarkRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getBookmark(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createBookmark(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-tb-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        assertEquals("false", r1.getHeaders().getFirst("X-Idempotency-Replayed"));

        ResponseEntity<?> r2 =
                controller.createBookmark(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-tb-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateTocBookmarkRequest mutated =
                new CreateTocBookmarkRequest(
                        "annual-report-alt", "{{chapter}}", "Page {{page}}", 5, false, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createBookmark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-tb-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsOutOfRangeTocDepthAndMissingIdempotencyKey() {
        CreateTocBookmarkRequest depthZero =
                new CreateTocBookmarkRequest(
                        "depth-zero", "{{title}}", "Page {{page}}", 0, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBookmark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-d0",
                                depthZero)
                        .getStatusCode());

        CreateTocBookmarkRequest depthSeven =
                new CreateTocBookmarkRequest(
                        "depth-seven", "{{title}}", "Page {{page}}", 7, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBookmark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-d7",
                                depthSeven)
                        .getStatusCode());

        CreateTocBookmarkRequest blankHeader =
                new CreateTocBookmarkRequest("blank-hdr", "   ", "Page {{page}}", 3, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBookmark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bh",
                                blankHeader)
                        .getStatusCode());

        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBookmark(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                null,
                                validReq())
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchRecomputesHmacAndTracksUsage() {
        TocBookmarkRecord created =
                (TocBookmarkRecord)
                        controller
                                .createBookmark(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);
        assertEquals(BookmarkStatus.DRAFT, created.status());
        assertEquals(3, created.tocDepth());

        ResponseEntity<?> patched =
                controller.updateBookmark(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateTocBookmarkRequest(
                                "board-pack-active",
                                "{{org}} | {{section}}",
                                "Confidential - {{page}} of {{total}}",
                                4,
                                true,
                                "ACTIVE",
                                1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        TocBookmarkRecord v2 = (TocBookmarkRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());
        assertEquals(BookmarkStatus.ACTIVE, v2.status());
        assertEquals(4, v2.tocDepth());
        assertNotEquals(created.bookmarkHmac(), v2.bookmarkHmac());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateBookmark(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateTocBookmarkRequest(
                                        "stale", null, null, null, null, null, 1))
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
        TocBookmarkRecord created =
                (TocBookmarkRecord)
                        controller
                                .createBookmark(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-del",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteBookmark(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getBookmark(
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
        R58TocBookmarkService tightSvc =
                new R58TocBookmarkService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R58TocBookmarkController tightCtrl = new R58TocBookmarkController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listBookmarks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listBookmarks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listBookmarks(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listBookmarks(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R58TocBookmarkController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/header-footer-toc-auto-bookmark"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/toc-bookmark"));
    }

    private CreateTocBookmarkRequest validReq() {
        return new CreateTocBookmarkRequest(
                "board-pack-2026",
                "{{title}} — {{date}}",
                "Page {{page}} of {{total}}",
                3,
                true,
                null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/toc-bookmark");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_58__create_rj_stirling_pdf_toc_bookmarks_f58.sql";
        String sql;
        try (InputStream is = R58TocBookmarkProductionTest.class.getResourceAsStream(path)) {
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
