package stirling.software.SPDF.r63binder;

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
import stirling.software.SPDF.r63binder.R63BinderModels.BinderMode;
import stirling.software.SPDF.r63binder.R63BinderModels.BinderStatus;
import stirling.software.SPDF.r63binder.R63BinderModels.ClosingBinderRecord;
import stirling.software.SPDF.r63binder.R63BinderModels.CreateBinderRequest;
import stirling.software.SPDF.r63binder.R63BinderModels.UpdateBinderRequest;

import tools.jackson.databind.ObjectMapper;

class R63BinderProductionTest {

    private static final String TEST_SECRET =
            "r63-closing-binder-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R63BinderRepository repository;
    private R63BinderService service;
    private R63BinderController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r63bind_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R63BinderRepository(ds);
        service =
                new R63BinderService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R63BinderController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/closing-binder");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listBinders(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createBinder(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createBinder(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        ClosingBinderRecord created = (ClosingBinderRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getBinder(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createBinder(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-bind-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        assertEquals("false", r1.getHeaders().getFirst("X-Idempotency-Replayed"));

        ResponseEntity<?> r2 =
                controller.createBinder(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-bind-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateBinderRequest mutated =
                new CreateBinderRequest(
                        "Series C Closing Binder", "HYPERLINKED_ZIP", 25, false, true, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createBinder(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bind-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsOutOfRangeDocumentsBadModeAndMissingIdempotencyKey() {
        CreateBinderRequest zeroDocs =
                new CreateBinderRequest("Empty Binder", "PDF_PORTFOLIO", 0, true, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBinder(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-z",
                                zeroDocs)
                        .getStatusCode());

        CreateBinderRequest tooManyDocs =
                new CreateBinderRequest("Huge Binder", "PDF_PORTFOLIO", 2001, true, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBinder(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-2001",
                                tooManyDocs)
                        .getStatusCode());

        CreateBinderRequest badMode =
                new CreateBinderRequest("Invalid Mode Binder", "TAR_GZ", 10, true, true, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBinder(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bm",
                                badMode)
                        .getStatusCode());

        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createBinder(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                null,
                                validReq())
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchRecomputesHmacAndTracksUsage() {
        ClosingBinderRecord created =
                (ClosingBinderRecord)
                        controller
                                .createBinder(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);
        assertEquals(BinderStatus.DRAFT, created.status());
        assertEquals(BinderMode.MERGED_INDEXED, created.binderMode());

        ResponseEntity<?> patched =
                controller.updateBinder(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateBinderRequest(
                                "Acme Acquisition Final Binder",
                                "PDF_PORTFOLIO",
                                120,
                                true,
                                false,
                                "SEALED",
                                1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        ClosingBinderRecord v2 = (ClosingBinderRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());
        assertEquals(BinderStatus.SEALED, v2.status());
        assertEquals(BinderMode.PDF_PORTFOLIO, v2.binderMode());
        assertEquals(120, v2.documentCount());
        assertNotEquals(created.manifestHmac(), v2.manifestHmac());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateBinder(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateBinderRequest("stale", null, null, null, null, null, 1))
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
        ClosingBinderRecord created =
                (ClosingBinderRecord)
                        controller
                                .createBinder(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-del",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteBinder(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getBinder(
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
        R63BinderService tightSvc =
                new R63BinderService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R63BinderController tightCtrl = new R63BinderController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listBinders(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listBinders(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listBinders(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listBinders(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R63BinderController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/portfolio-closing-binder-assembler"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/closing-binder"));
    }

    private CreateBinderRequest validReq() {
        return new CreateBinderRequest(
                "Acme Acquisition Closing Binder", "MERGED_INDEXED", 84, true, true, null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/closing-binder");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_63__create_rj_stirling_pdf_closing_binders_f63.sql";
        String sql;
        try (InputStream is = R63BinderProductionTest.class.getResourceAsStream(path)) {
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
