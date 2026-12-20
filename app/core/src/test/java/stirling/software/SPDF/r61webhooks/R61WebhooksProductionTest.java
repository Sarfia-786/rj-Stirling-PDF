package stirling.software.SPDF.r61webhooks;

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
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.CreateWebhookRequest;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.UpdateWebhookRequest;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.UsageSummaryResponse;
import stirling.software.SPDF.r61webhooks.R61WebhooksModels.WebhookPipelineRecord;

import tools.jackson.databind.ObjectMapper;

class R61WebhooksProductionTest {

    private static final String TEST_SECRET =
            "r61-webhooks-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R61WebhooksRepository repository;
    private R61WebhooksService service;
    private R61WebhooksController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r61wh_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R61WebhooksRepository(ds);
        service =
                new R61WebhooksService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R61WebhooksController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/webhook-pipeline");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listSubscriptions(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createSubscription(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createSubscription(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        WebhookPipelineRecord created = (WebhookPipelineRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getSubscription(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createSubscription(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-wh-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        WebhookPipelineRecord rec = (WebhookPipelineRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.signingSecretHmac().length());

        ResponseEntity<?> r2 =
                controller.createSubscription(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-wh-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateWebhookRequest mutated =
                new CreateWebhookRequest(
                        null,
                        "Different Hook",
                        "https://hooks.other.example/pdf",
                        "JOB_FAILED",
                        5,
                        5000,
                        "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createSubscription(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-wh-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsNonHttpsUrlAndBadTimeout() {
        CreateWebhookRequest httpUrl =
                new CreateWebhookRequest(
                        null,
                        "Plain HTTP",
                        "http://insecure.example/hook",
                        "ALL",
                        3,
                        5000,
                        "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createSubscription(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-http",
                                httpUrl)
                        .getStatusCode());

        CreateWebhookRequest badTimeout =
                new CreateWebhookRequest(
                        null,
                        "Too Fast",
                        "https://hooks.example.com/events",
                        "ALL",
                        3,
                        50,
                        "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createSubscription(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-to",
                                badTimeout)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        WebhookPipelineRecord created =
                (WebhookPipelineRecord)
                        controller
                                .createSubscription(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateSubscription(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateWebhookRequest(
                                1L,
                                "ERP CloudEvents v2",
                                null,
                                "JOB_COMPLETED",
                                5,
                                10000,
                                "PAUSED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        WebhookPipelineRecord v2 = (WebhookPipelineRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("PAUSED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateSubscription(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateWebhookRequest(1L, "Stale", null, null, null, null, null))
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
                        .deleteSubscription(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getSubscription(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R61WebhooksService tightSvc =
                new R61WebhooksService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R61WebhooksController tightCtrl = new R61WebhooksController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listSubscriptions(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listSubscriptions(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listSubscriptions(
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
                        .listSubscriptions(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R61WebhooksController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/r03-cloudevents-webhook-pipeline"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/webhook-pipeline"));
    }

    private CreateWebhookRequest validReq() {
        return new CreateWebhookRequest(
                null,
                "ERP CloudEvents Sink",
                "https://hooks.erp.example.com/stirling",
                "ALL",
                3,
                5000,
                "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/webhook-pipeline");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_61__create_rj_stirling_pdf_webhook_pipelines_f61.sql";
        String sql;
        try (InputStream is = R61WebhooksProductionTest.class.getResourceAsStream(path)) {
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
