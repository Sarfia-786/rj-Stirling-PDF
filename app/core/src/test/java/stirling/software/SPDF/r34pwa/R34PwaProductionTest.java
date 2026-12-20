package stirling.software.SPDF.r34pwa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r34pwa.R34PwaModels.CloudEventEnvelope;
import stirling.software.SPDF.r34pwa.R34PwaModels.CreateSubscriptionRequest;
import stirling.software.SPDF.r34pwa.R34PwaModels.PwaSubscriptionRecord;
import stirling.software.SPDF.r34pwa.R34PwaModels.UpdateSubscriptionRequest;
import stirling.software.SPDF.r34pwa.R34PwaModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R34PwaProductionTest {

    private static final String TEST_HMAC_SECRET =
            "r34-pwa-production-test-hmac-secret-at-least-32-bytes";
    private static final String VALID_VAPID_KEY =
            "BEl62iUYgUivxIkv69yViEuiBIa-Ib9-SkvMeAtA3LFgDzkrxZJjSgSnfckjBJuBkr3qBUYIHBQFLXYp5Nksh8U";
    private static final String VALID_ENDPOINT =
            "https://fcm.googleapis.com/fcm/send/device-token-abc123";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R34PwaRepository repository;
    private R34PwaService service;
    private R34PwaController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        DataSource dataSource = createH2DataSource();
        keepAliveConnection = dataSource.getConnection();
        applyMigration(keepAliveConnection);
        tokenCodec = new PlatformTokenCodec(TEST_HMAC_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R34PwaRepository(dataSource, objectMapper);
        service =
                new R34PwaService(
                        repository, objectMapper, Clock.systemUTC(), 60, Duration.ofMinutes(1));
        controller = new R34PwaController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void authRequiredAndTenantIsolationEnforced() {
        MockHttpServletRequest unauthReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/pwa-push");
        ResponseEntity<?> unauthResp = controller.listSubscriptions(unauthReq, null, null, null);
        assertEquals(HttpStatus.UNAUTHORIZED, unauthResp.getStatusCode());

        // Viewer role cannot write -> 403
        MockHttpServletRequest viewerWriteReq =
                authedRequest("POST", "tenant-a", "viewer-1", Set.of("VIEWER"));
        ResponseEntity<?> viewerWriteResp =
                controller.createSubscription(viewerWriteReq, "idem-viewer", validCreateRequest());
        assertEquals(HttpStatus.FORBIDDEN, viewerWriteResp.getStatusCode());

        // Cross-tenant X-Tenant-Id header spoofing -> 403
        MockHttpServletRequest spoofReq =
                authedRequest("GET", "tenant-a", "admin-a", Set.of("ADMIN"));
        spoofReq.removeHeader("X-Tenant-Id");
        spoofReq.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<?> spoofResp = controller.listSubscriptions(spoofReq, null, null, null);
        assertEquals(HttpStatus.FORBIDDEN, spoofResp.getStatusCode());

        // Tenant A creates a subscription; Tenant B cannot read or delete it -> 404
        MockHttpServletRequest createA =
                authedRequest("POST", "tenant-a", "op-a", Set.of("OPERATOR"));
        ResponseEntity<?> createdResp =
                controller.createSubscription(createA, "idem-iso-1", validCreateRequest());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        PwaSubscriptionRecord created = (PwaSubscriptionRecord) createdResp.getBody();
        assertNotNull(created);

        MockHttpServletRequest getB = authedRequest("GET", "tenant-b", "admin-b", Set.of("ADMIN"));
        ResponseEntity<?> getBResp = controller.getSubscription(getB, created.id());
        assertEquals(HttpStatus.NOT_FOUND, getBResp.getStatusCode());

        MockHttpServletRequest delB =
                authedRequest("DELETE", "tenant-b", "admin-b", Set.of("ADMIN"));
        ResponseEntity<?> delBResp = controller.deleteSubscription(delB, created.id());
        assertEquals(HttpStatus.NOT_FOUND, delBResp.getStatusCode());
    }

    @Test
    void createSubscriptionPersistsAndHashesVapidKey() {
        MockHttpServletRequest req =
                authedRequest("POST", "tenant-a", "editor-1", Set.of("EDITOR"));
        ResponseEntity<?> resp =
                controller.createSubscription(req, "idem-create-1", validCreateRequest());

        assertEquals(HttpStatus.CREATED, resp.getStatusCode());
        assertEquals("\"1\"", resp.getHeaders().getFirst(HttpHeaders.ETAG));
        assertEquals("false", resp.getHeaders().getFirst("X-Idempotency-Replayed"));

        PwaSubscriptionRecord record = (PwaSubscriptionRecord) resp.getBody();
        assertNotNull(record);
        assertEquals("tenant-a", record.tenantId());
        assertEquals("device-pixel-9", record.deviceId());
        assertEquals(VALID_ENDPOINT, record.endpointUrl());
        assertEquals("STALE_WHILE_REVALIDATE", record.cacheStrategy());
        assertEquals(256, record.offlineQuotaMb());
        assertEquals("ACTIVE", record.status());
        assertEquals(1L, record.version());
        assertEquals(64, record.vapidKeySha256().length());
        assertFalse(record.vapidKeySha256().contains(VALID_VAPID_KEY));
        assertEquals(R34PwaService.sha256Hex(VALID_VAPID_KEY), record.vapidKeySha256());
    }

    @Test
    void idempotentReplayReturns200AndPayloadMismatchReturns409() {
        MockHttpServletRequest req1 = authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> first =
                controller.createSubscription(req1, "idem-replay-key", validCreateRequest());
        assertEquals(HttpStatus.CREATED, first.getStatusCode());
        PwaSubscriptionRecord firstBody = (PwaSubscriptionRecord) first.getBody();
        assertNotNull(firstBody);

        // Identical replay -> 200 OK with same ID
        MockHttpServletRequest req2 = authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> replay =
                controller.createSubscription(req2, "idem-replay-key", validCreateRequest());
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotency-Replayed"));
        PwaSubscriptionRecord replayBody = (PwaSubscriptionRecord) replay.getBody();
        assertNotNull(replayBody);
        assertEquals(firstBody.id(), replayBody.id());

        // Same key with different payload -> 409 Conflict
        CreateSubscriptionRequest mutated =
                new CreateSubscriptionRequest(
                        "device-pixel-9",
                        VALID_ENDPOINT,
                        VALID_VAPID_KEY,
                        "CACHE_FIRST",
                        512,
                        List.of("JOB_COMPLETE"));
        MockHttpServletRequest req3 = authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> conflict =
                controller.createSubscription(req3, "idem-replay-key", mutated);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    void ssrfAndPlainHttpEndpointRejectedWith400() {
        List<String> invalidEndpoints =
                List.of(
                        "http://fcm.googleapis.com/fcm/send/insecure",
                        "https://localhost/push",
                        "https://sub.localhost/push",
                        "https://127.0.0.1/push",
                        "https://10.0.0.5/push",
                        "https://172.16.10.2/push",
                        "https://192.168.1.42/push",
                        "https://169.254.169.254/latest/meta-data",
                        "https://[::1]/push",
                        "https://metadata.google.internal/computeMetadata/v1/");

        int i = 0;
        for (String badUrl : invalidEndpoints) {
            CreateSubscriptionRequest badReq =
                    new CreateSubscriptionRequest(
                            "device-ssrf-" + i,
                            badUrl,
                            VALID_VAPID_KEY,
                            "CACHE_FIRST",
                            128,
                            List.of("JOB_COMPLETE"));
            MockHttpServletRequest req =
                    authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR"));
            ResponseEntity<?> resp =
                    controller.createSubscription(req, "idem-ssrf-" + (i++), badReq);
            assertEquals(
                    HttpStatus.BAD_REQUEST,
                    resp.getStatusCode(),
                    "Expected 400 for blocked endpoint: " + badUrl);
        }
    }

    @Test
    void cacheStrategyAndOfflineQuotaValidation() {
        // Invalid cacheStrategy -> 400
        CreateSubscriptionRequest badStrategy =
                new CreateSubscriptionRequest(
                        "device-1",
                        VALID_ENDPOINT,
                        VALID_VAPID_KEY,
                        "NO_CACHE",
                        128,
                        List.of("JOB_COMPLETE"));
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createSubscription(
                                authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bad-strat",
                                badStrategy)
                        .getStatusCode());

        // Quota below 10 -> 400
        CreateSubscriptionRequest tooSmall =
                new CreateSubscriptionRequest(
                        "device-2",
                        VALID_ENDPOINT,
                        VALID_VAPID_KEY,
                        "CACHE_FIRST",
                        9,
                        List.of("JOB_COMPLETE"));
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createSubscription(
                                authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-quota-9",
                                tooSmall)
                        .getStatusCode());

        // Quota above 2048 -> 400
        CreateSubscriptionRequest tooLarge =
                new CreateSubscriptionRequest(
                        "device-3",
                        VALID_ENDPOINT,
                        VALID_VAPID_KEY,
                        "NETWORK_FIRST",
                        2049,
                        List.of("JOB_COMPLETE"));
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createSubscription(
                                authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-quota-2049",
                                tooLarge)
                        .getStatusCode());

        // Boundary valid quotas: 10 and 2048 -> 201
        CreateSubscriptionRequest minValid =
                new CreateSubscriptionRequest(
                        "device-min",
                        VALID_ENDPOINT,
                        VALID_VAPID_KEY,
                        "CACHE_FIRST",
                        10,
                        List.of("JOB_COMPLETE"));
        assertEquals(
                HttpStatus.CREATED,
                controller
                        .createSubscription(
                                authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-quota-10",
                                minValid)
                        .getStatusCode());

        CreateSubscriptionRequest maxValid =
                new CreateSubscriptionRequest(
                        "device-max",
                        VALID_ENDPOINT,
                        VALID_VAPID_KEY,
                        "NETWORK_FIRST",
                        2048,
                        List.of("OFFLINE_SYNC"));
        assertEquals(
                HttpStatus.CREATED,
                controller
                        .createSubscription(
                                authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-quota-2048",
                                maxValid)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchReturns409OnStaleVersion() {
        ResponseEntity<?> createdResp =
                controller.createSubscription(
                        authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-opt-lock",
                        validCreateRequest());
        PwaSubscriptionRecord created = (PwaSubscriptionRecord) createdResp.getBody();
        assertNotNull(created);
        assertEquals(1L, created.version());

        // Valid PATCH with expectedVersion = 1 -> 200, version = 2
        UpdateSubscriptionRequest validPatch =
                new UpdateSubscriptionRequest(
                        1L,
                        null,
                        null,
                        "NETWORK_FIRST",
                        512,
                        List.of("JOB_COMPLETE", "BATCH_READY"),
                        "PAUSED");
        ResponseEntity<?> patchOk =
                controller.updateSubscription(
                        authedRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        null,
                        validPatch);
        assertEquals(HttpStatus.OK, patchOk.getStatusCode());
        assertEquals("\"2\"", patchOk.getHeaders().getFirst(HttpHeaders.ETAG));
        PwaSubscriptionRecord updated = (PwaSubscriptionRecord) patchOk.getBody();
        assertNotNull(updated);
        assertEquals(2L, updated.version());
        assertEquals("NETWORK_FIRST", updated.cacheStrategy());
        assertEquals(512, updated.offlineQuotaMb());
        assertEquals("PAUSED", updated.status());

        // Stale PATCH with expectedVersion = 1 -> 409 Conflict
        UpdateSubscriptionRequest stalePatch =
                new UpdateSubscriptionRequest(1L, null, null, "CACHE_FIRST", 64, null, "ACTIVE");
        ResponseEntity<?> patchConflict =
                controller.updateSubscription(
                        authedRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        null,
                        stalePatch);
        assertEquals(HttpStatus.CONFLICT, patchConflict.getStatusCode());
    }

    @Test
    void listGetAndDeleteLifecycle() {
        ResponseEntity<?> createResp =
                controller.createSubscription(
                        authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-lifecycle",
                        validCreateRequest());
        PwaSubscriptionRecord created = (PwaSubscriptionRecord) createResp.getBody();
        assertNotNull(created);

        ResponseEntity<?> listResp =
                controller.listSubscriptions(
                        authedRequest("GET", "tenant-a", "viewer-1", Set.of("VIEWER")),
                        "ACTIVE",
                        20,
                        0);
        assertEquals(HttpStatus.OK, listResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> listBody = (Map<String, Object>) listResp.getBody();
        assertNotNull(listBody);
        assertEquals(1, listBody.get("count"));

        ResponseEntity<?> getResp =
                controller.getSubscription(
                        authedRequest("GET", "tenant-a", "viewer-1", Set.of("VIEWER")),
                        created.id());
        assertEquals(HttpStatus.OK, getResp.getStatusCode());

        ResponseEntity<?> delResp =
                controller.deleteSubscription(
                        authedRequest("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                        created.id());
        assertEquals(HttpStatus.OK, delResp.getStatusCode());

        ResponseEntity<?> afterDel =
                controller.getSubscription(
                        authedRequest("GET", "tenant-a", "viewer-1", Set.of("VIEWER")),
                        created.id());
        assertEquals(HttpStatus.NOT_FOUND, afterDel.getStatusCode());
    }

    @Test
    void immutableUsageLedgerAggregatesOperations() {
        ResponseEntity<?> createdResp =
                controller.createSubscription(
                        authedRequest("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-usage-1",
                        validCreateRequest());
        PwaSubscriptionRecord created = (PwaSubscriptionRecord) createdResp.getBody();
        assertNotNull(created);

        // Update once to add a second ledger entry
        controller.updateSubscription(
                authedRequest("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                created.id(),
                "\"1\"",
                new UpdateSubscriptionRequest(
                        null, null, null, "CACHE_FIRST", 300, null, "ACTIVE"));

        ResponseEntity<?> usageResp =
                controller.getUsage(
                        authedRequest("GET", "tenant-a", "viewer-1", Set.of("VIEWER")), 20);
        assertEquals(HttpStatus.OK, usageResp.getStatusCode());
        UsageSummaryResponse summary = (UsageSummaryResponse) usageResp.getBody();
        assertNotNull(summary);
        assertEquals("tenant-a", summary.tenantId());
        assertEquals(1L, summary.totalSubscriptions());
        assertEquals(1L, summary.activeSubscriptions());
        assertEquals(300L, summary.totalOfflineQuotaMb());
        assertEquals(2L, summary.totalOperations());
        assertEquals(1L, summary.operationsByType().get("SUBSCRIPTION_CREATED"));
        assertEquals(1L, summary.operationsByType().get("SUBSCRIPTION_UPDATED"));
        assertEquals(2, summary.recentLedger().size());
    }

    @Test
    void rateLimiterEnforces429PerTenant() {
        R34PwaService tightService =
                new R34PwaService(
                        repository, objectMapper, Clock.systemUTC(), 2, Duration.ofMinutes(1));
        R34PwaController tightController = new R34PwaController(tightService, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightController
                        .listSubscriptions(
                                authedRequest("GET", "tenant-rl", "v1", Set.of("VIEWER")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightController
                        .listSubscriptions(
                                authedRequest("GET", "tenant-rl", "v1", Set.of("VIEWER")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightController
                        .listSubscriptions(
                                authedRequest("GET", "tenant-rl", "v1", Set.of("VIEWER")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        // Separate tenant has an independent quota
        assertEquals(
                HttpStatus.OK,
                tightController
                        .listSubscriptions(
                                authedRequest("GET", "tenant-other", "v2", Set.of("VIEWER")),
                                null,
                                null,
                                null)
                        .getStatusCode());
    }

    @Test
    void cloudEventsSseStreamAndDualRouteMappingVerified() {
        RequestMapping mapping = R34PwaController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(
                paths.contains("/api/v2/rj_stirling_pdf/offline-first-responsive-pwa-push-alerts"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/pwa-push"));

        SseEmitter emitter =
                controller.streamEvents(
                        authedRequest("GET", "tenant-sse", "viewer-sse", Set.of("VIEWER")));
        assertNotNull(emitter);
        assertEquals(1, service.activeStreamCount("tenant-sse"));

        ResponseEntity<?> createdResp =
                controller.createSubscription(
                        authedRequest("POST", "tenant-sse", "op-sse", Set.of("OPERATOR")),
                        "idem-sse-1",
                        validCreateRequest());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());

        List<CloudEventEnvelope> events = service.getRecentEvents("tenant-sse");
        assertEquals(1, events.size());
        CloudEventEnvelope evt = events.get(0);
        assertEquals("1.0", evt.specversion());
        assertEquals("com.signet.r43.offline_first_responsive_pwa_push_alerts.v1", evt.type());
        assertEquals("tenant-sse", evt.tenantid());
        assertEquals("created", evt.data().get("action"));
    }

    private CreateSubscriptionRequest validCreateRequest() {
        return new CreateSubscriptionRequest(
                "device-pixel-9",
                VALID_ENDPOINT,
                VALID_VAPID_KEY,
                "STALE_WHILE_REVALIDATE",
                256,
                List.of("JOB_COMPLETE", "OFFLINE_SYNC"));
    }

    private MockHttpServletRequest authedRequest(
            String method, String tenantId, String principalId, Set<String> roles) {
        // PlatformTokenCodec.issueBearerToken takes tenantId FIRST and principalId SECOND
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest request =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/pwa-push");
        request.addHeader("Authorization", "Bearer " + token);
        request.addHeader("X-Tenant-Id", tenantId);
        request.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return request;
    }

    private static DataSource createH2DataSource() {
        String url =
                "jdbc:h2:mem:r34pwa_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1";
        return new SimpleDriverDataSource(url, "sa", "");
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String resourcePath =
                "/db/migration/V43_34__create_rj_stirling_pdf_pwa_subscriptions_f34.sql";
        String sql;
        try (InputStream is = R34PwaProductionTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(is, "Migration resource not found: " + resourcePath);
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("--")) {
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

    private static final class SimpleDriverDataSource implements DataSource {
        private final String url;
        private final String user;
        private final String password;

        private SimpleDriverDataSource(String url, String user, String password) {
            this.url = url;
            this.user = user;
            this.password = password;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
