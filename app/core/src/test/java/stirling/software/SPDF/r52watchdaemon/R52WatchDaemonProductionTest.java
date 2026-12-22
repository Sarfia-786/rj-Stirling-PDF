package stirling.software.SPDF.r52watchdaemon;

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
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.CreateWatchDaemonRequest;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.UpdateWatchDaemonRequest;
import stirling.software.SPDF.r52watchdaemon.R52WatchDaemonModels.WatchDaemonRecord;

import tools.jackson.databind.ObjectMapper;

class R52WatchDaemonProductionTest {

    private static final String TEST_SECRET =
            "r52-watch-daemon-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R52WatchDaemonRepository repository;
    private R52WatchDaemonService service;
    private R52WatchDaemonController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r52watch_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R52WatchDaemonRepository(ds);
        service =
                new R52WatchDaemonService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R52WatchDaemonController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/watch-daemon");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listDaemons(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createDaemon(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createDaemon(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        WatchDaemonRecord created = (WatchDaemonRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getDaemon(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createDaemon(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-wd-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());

        ResponseEntity<?> r2 =
                controller.createDaemon(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-wd-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateWatchDaemonRequest mutated =
                new CreateWatchDaemonRequest(
                        "other-daemon",
                        "CLOUDFLARE_R2",
                        "r2://stirling-other/inbox",
                        60,
                        25,
                        true,
                        null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createDaemon(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-wd-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidPollIntervalBatchSizeAndSourceUri() {
        CreateWatchDaemonRequest badPoll =
                new CreateWatchDaemonRequest(
                        "bad-poll", "S3_BUCKET", "s3://bucket/prefix", 2, 50, false, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createDaemon(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bpoll",
                                badPoll)
                        .getStatusCode());

        CreateWatchDaemonRequest badBatch =
                new CreateWatchDaemonRequest(
                        "bad-batch", "S3_BUCKET", "s3://bucket/prefix", 30, 1500, false, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createDaemon(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bbatch",
                                badBatch)
                        .getStatusCode());

        CreateWatchDaemonRequest badUri =
                new CreateWatchDaemonRequest(
                        "bad-uri", "GCS_BUCKET", "s3://wrong-scheme/in", 30, 10, false, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createDaemon(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-buri",
                                badUri)
                        .getStatusCode());
    }

    @Test
    void daemonHmacVerificationAndTamperDetection() {
        ResponseEntity<?> resp =
                controller.createDaemon(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-hmac-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, resp.getStatusCode());
        WatchDaemonRecord created = (WatchDaemonRecord) resp.getBody();
        assertNotNull(created);
        assertTrue(service.verifyDaemonHmac(created));

        WatchDaemonRecord tampered =
                new WatchDaemonRecord(
                        created.id(),
                        created.tenantId(),
                        created.idempotencyKey(),
                        created.daemonName(),
                        created.sourceType(),
                        created.sourceUri(),
                        created.pollIntervalSec(),
                        created.maxBatchSize(),
                        created.deleteOnSuccess(),
                        "0000000000000000000000000000000000000000000000000000000000000000",
                        created.status(),
                        created.payloadSha256(),
                        created.version(),
                        created.createdBy(),
                        created.createdAt(),
                        created.updatedAt());
        assertFalse(service.verifyDaemonHmac(tampered));
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        WatchDaemonRecord created =
                (WatchDaemonRecord)
                        controller
                                .createDaemon(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateDaemon(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateWatchDaemonRequest(
                                "invoices-r2-paused",
                                "CLOUDFLARE_R2",
                                "r2://invoices/incoming",
                                120,
                                100,
                                true,
                                "PAUSED",
                                1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        WatchDaemonRecord v2 = (WatchDaemonRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());
        assertTrue(service.verifyDaemonHmac(v2));

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateDaemon(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateWatchDaemonRequest(
                                        "Stale", null, null, null, null, null, null, 1))
                        .getStatusCode());

        assertEquals(
                HttpStatus.OK,
                controller
                        .getUsage(authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), null, 10)
                        .getStatusCode());

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteDaemon(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getDaemon(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R52WatchDaemonService tightSvc =
                new R52WatchDaemonService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R52WatchDaemonController tightCtrl = new R52WatchDaemonController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listDaemons(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listDaemons(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listDaemons(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listDaemons(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R52WatchDaemonController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/watched-folder-s3-r2-batch-daemon"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/watch-daemon"));
    }

    private CreateWatchDaemonRequest validReq() {
        return new CreateWatchDaemonRequest(
                "invoices-s3-watcher",
                "S3_BUCKET",
                "s3://stirling-invoices/inbox",
                30,
                50,
                false,
                null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/watch-daemon");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_52__create_rj_stirling_pdf_watch_daemons_f52.sql";
        String sql;
        try (InputStream is = R52WatchDaemonProductionTest.class.getResourceAsStream(path)) {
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
