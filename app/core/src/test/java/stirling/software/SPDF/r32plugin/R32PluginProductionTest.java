package stirling.software.SPDF.r32plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r32plugin.R32PluginModels.CloudEventEnvelope;
import stirling.software.SPDF.r32plugin.R32PluginModels.CreatePluginManifestRequest;
import stirling.software.SPDF.r32plugin.R32PluginModels.PluginManifestRecord;
import stirling.software.SPDF.r32plugin.R32PluginModels.UpdatePluginManifestRequest;
import stirling.software.SPDF.r32plugin.R32PluginModels.UsageSummary;

import tools.jackson.databind.ObjectMapper;

class R32PluginProductionTest {

    private static final String TEST_SECRET = "r32-plugin-runtime-production-test-hmac-secret-2026";
    private static final String TENANT_A = "tenant-alpha";
    private static final String TENANT_B = "tenant-beta";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R32PluginRepository repository;
    private R32PluginService service;
    private R32PluginController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        DataSource dataSource = createIsolatedH2DataSourceIfAvailable();
        repository = new R32PluginRepository(dataSource, objectMapper);
        service = new R32PluginService(repository, Clock.systemUTC(), 60);
        controller = new R32PluginController(authGuard, service);
    }

    @Test
    void createAndGetAndListManifest_validManifestPersistsAndEmitsCloudEvent() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-1", Set.of("OPERATOR"), Duration.ofHours(1));
        List<String> perms = List.of("pdf.read", "ocr.run");
        String sig =
                R32PluginService.computeManifestSignatureSha256(
                        "invoice-ocr-hook", "1.2.0", "pdf.post_process", perms, 256, 4000);
        CreatePluginManifestRequest req =
                new CreatePluginManifestRequest(
                        "idem-create-1",
                        "invoice-ocr-hook",
                        "1.2.0",
                        "pdf.post_process",
                        perms,
                        sig,
                        256,
                        4000,
                        true);

        ResponseEntity<Object> createResp =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token), "idem-create-1", req);

        assertEquals(HttpStatus.CREATED, createResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) createResp.getBody();
        assertNotNull(body);
        assertEquals(Boolean.FALSE, body.get("replayed"));

        PluginManifestRecord created = (PluginManifestRecord) body.get("manifest");
        assertNotNull(created);
        assertEquals(TENANT_A, created.tenantId());
        assertEquals("invoice-ocr-hook", created.pluginSlug());
        assertEquals(1, created.version());
        assertEquals(List.of("ocr.run", "pdf.read"), created.permissions());

        CloudEventEnvelope event = (CloudEventEnvelope) body.get("cloudEvent");
        assertNotNull(event);
        assertEquals("1.0", event.specversion());
        assertEquals("com.signet.r43.sandboxed_plugin_marketplace_hook_runtime.v1", event.type());
        assertEquals(created.id(), event.subject());

        ResponseEntity<Object> getResp =
                controller.getManifest(authedRequest("GET", TENANT_A, token), created.id());
        assertEquals(HttpStatus.OK, getResp.getStatusCode());
        PluginManifestRecord fetched = (PluginManifestRecord) getResp.getBody();
        assertNotNull(fetched);
        assertEquals(created.id(), fetched.id());

        ResponseEntity<Object> listResp =
                controller.listManifests(
                        authedRequest("GET", TENANT_A, token), "pdf.post_process", true, 20);
        assertEquals(HttpStatus.OK, listResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> listBody = (Map<String, Object>) listResp.getBody();
        assertNotNull(listBody);
        assertEquals(1, listBody.get("count"));
    }

    @Test
    void createManifest_idempotentReplayReturns200_andPayloadConflictReturns409() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-2", Set.of("ADMIN"), Duration.ofHours(1));
        List<String> perms = List.of("pdf.read", "webhook.emit");
        String sig1 =
                R32PluginService.computeManifestSignatureSha256(
                        "audit-webhook", "1.0.0", "pdf.signed", perms, 128, 3000);
        CreatePluginManifestRequest req1 =
                new CreatePluginManifestRequest(
                        "idem-replay-key",
                        "audit-webhook",
                        "1.0.0",
                        "pdf.signed",
                        perms,
                        sig1,
                        128,
                        3000,
                        true);

        ResponseEntity<Object> first =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token), "idem-replay-key", req1);
        assertEquals(HttpStatus.CREATED, first.getStatusCode());

        ResponseEntity<Object> replay =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token), "idem-replay-key", req1);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotent-Replay"));
        @SuppressWarnings("unchecked")
        Map<String, Object> replayBody = (Map<String, Object>) replay.getBody();
        assertNotNull(replayBody);
        assertEquals(Boolean.TRUE, replayBody.get("replayed"));

        String sig2 =
                R32PluginService.computeManifestSignatureSha256(
                        "audit-webhook", "2.0.0", "pdf.signed", perms, 128, 3000);
        CreatePluginManifestRequest conflictingReq =
                new CreatePluginManifestRequest(
                        "idem-replay-key",
                        "audit-webhook",
                        "2.0.0",
                        "pdf.signed",
                        perms,
                        sig2,
                        128,
                        3000,
                        true);
        ResponseEntity<Object> conflict =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token), "idem-replay-key", conflictingReq);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    void createManifest_rejectsDangerousPermissionsWith400() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-3", Set.of("OPERATOR"), Duration.ofHours(1));

        for (String dangerous : List.of("fs.root", "net.raw")) {
            List<String> perms = List.of("pdf.read", dangerous);
            String sig =
                    R32PluginService.computeManifestSignatureSha256(
                            "bad-plugin", "1.0.0", "pdf.merge", perms, 128, 2000);
            CreatePluginManifestRequest req =
                    new CreatePluginManifestRequest(
                            "idem-perm-" + dangerous,
                            "bad-plugin",
                            "1.0.0",
                            "pdf.merge",
                            perms,
                            sig,
                            128,
                            2000,
                            true);
            ResponseEntity<Object> resp =
                    controller.createManifest(
                            authedRequest("POST", TENANT_A, token), "idem-perm-" + dangerous, req);
            assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) resp.getBody();
            assertNotNull(body);
            assertEquals("INVALID_PERMISSIONS", body.get("code"));
        }
    }

    @Test
    void createManifest_enforcesSandboxMemoryAndTimeoutGuardrails() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-4", Set.of("OPERATOR"), Duration.ofHours(1));
        List<String> perms = List.of("pdf.write");

        int[][] invalidBounds = {{8, 1000}, {1024, 1000}, {128, 50}, {128, 60_000}};
        int idx = 0;
        for (int[] bounds : invalidBounds) {
            idx++;
            String sig =
                    R32PluginService.computeManifestSignatureSha256(
                            "bounds-plugin", "1.0.0", "pdf.split", perms, bounds[0], bounds[1]);
            CreatePluginManifestRequest req =
                    new CreatePluginManifestRequest(
                            "idem-bounds-" + idx,
                            "bounds-plugin",
                            "1.0.0",
                            "pdf.split",
                            perms,
                            sig,
                            bounds[0],
                            bounds[1],
                            true);
            ResponseEntity<Object> resp =
                    controller.createManifest(
                            authedRequest("POST", TENANT_A, token), "idem-bounds-" + idx, req);
            assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) resp.getBody();
            assertNotNull(body);
            assertEquals("SANDBOX_LIMIT_EXCEEDED", body.get("code"));
        }
    }

    @Test
    void createManifest_rejectsTamperedSha256SignatureWith400() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-5", Set.of("OPERATOR"), Duration.ofHours(1));
        String wrongSig = "a".repeat(64);
        CreatePluginManifestRequest req =
                new CreatePluginManifestRequest(
                        "idem-bad-sig",
                        "signed-plugin",
                        "1.0.0",
                        "pdf.ocr",
                        List.of("ocr.run"),
                        wrongSig,
                        128,
                        5000,
                        true);

        ResponseEntity<Object> resp =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token), "idem-bad-sig", req);

        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) resp.getBody();
        assertNotNull(body);
        assertEquals("INVALID_MANIFEST_SIGNATURE", body.get("code"));
    }

    @Test
    void patchManifest_enforcesOptimisticLockingAndReturns409OnStaleVersion() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-6", Set.of("EDITOR"), Duration.ofHours(1));
        List<String> perms = List.of("pdf.read");
        String sig1 =
                R32PluginService.computeManifestSignatureSha256(
                        "watermark-hook", "1.0.0", "pdf.export", perms, 64, 1500);
        ResponseEntity<Object> createdResp =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token),
                        "idem-patch-1",
                        new CreatePluginManifestRequest(
                                "idem-patch-1",
                                "watermark-hook",
                                "1.0.0",
                                "pdf.export",
                                perms,
                                sig1,
                                64,
                                1500,
                                true));
        @SuppressWarnings("unchecked")
        PluginManifestRecord created =
                (PluginManifestRecord)
                        ((Map<String, Object>) createdResp.getBody()).get("manifest");

        String sig2 =
                R32PluginService.computeManifestSignatureSha256(
                        "watermark-hook",
                        "1.1.0",
                        "pdf.export",
                        List.of("pdf.read", "pdf.write"),
                        128,
                        2500);
        UpdatePluginManifestRequest validUpdate =
                new UpdatePluginManifestRequest(
                        "1.1.0",
                        null,
                        List.of("pdf.read", "pdf.write"),
                        sig2,
                        128,
                        2500,
                        true,
                        "ACTIVE",
                        1);

        ResponseEntity<Object> okPatch =
                controller.updateManifest(
                        authedRequest("PATCH", TENANT_A, token), created.id(), null, validUpdate);
        assertEquals(HttpStatus.OK, okPatch.getStatusCode());
        @SuppressWarnings("unchecked")
        PluginManifestRecord updated =
                (PluginManifestRecord) ((Map<String, Object>) okPatch.getBody()).get("manifest");
        assertEquals(2, updated.version());
        assertEquals("1.1.0", updated.pluginVersion());

        ResponseEntity<Object> stalePatch =
                controller.updateManifest(
                        authedRequest("PATCH", TENANT_A, token), created.id(), null, validUpdate);
        assertEquals(HttpStatus.CONFLICT, stalePatch.getStatusCode());
    }

    @Test
    void deleteManifest_deletesRecordAndSubsequentGetReturns404() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-op-7", Set.of("ADMIN"), Duration.ofHours(1));
        List<String> perms = List.of("webhook.emit");
        String sig =
                R32PluginService.computeManifestSignatureSha256(
                        "temp-hook", "0.9.0", "pdf.delete", perms, 32, 500);
        ResponseEntity<Object> createdResp =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token),
                        "idem-del-1",
                        new CreatePluginManifestRequest(
                                "idem-del-1",
                                "temp-hook",
                                "0.9.0",
                                "pdf.delete",
                                perms,
                                sig,
                                32,
                                500,
                                true));
        @SuppressWarnings("unchecked")
        PluginManifestRecord created =
                (PluginManifestRecord)
                        ((Map<String, Object>) createdResp.getBody()).get("manifest");

        ResponseEntity<Object> delResp =
                controller.deleteManifest(authedRequest("DELETE", TENANT_A, token), created.id());
        assertEquals(HttpStatus.OK, delResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> delBody = (Map<String, Object>) delResp.getBody();
        assertNotNull(delBody);
        assertEquals(Boolean.TRUE, delBody.get("deleted"));

        ResponseEntity<Object> getAfterDelete =
                controller.getManifest(authedRequest("GET", TENANT_A, token), created.id());
        assertEquals(HttpStatus.NOT_FOUND, getAfterDelete.getStatusCode());
    }

    @Test
    void authGuard_enforces401Unauthenticated_403ViewerWrite_andCrossTenantIsolation() {
        MockHttpServletRequest unauthed =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/plugin-runtime");
        unauthed.addHeader("X-Tenant-Id", TENANT_A);
        ResponseEntity<Object> resp401 = controller.listManifests(unauthed, null, null, 20);
        assertEquals(HttpStatus.UNAUTHORIZED, resp401.getStatusCode());

        String viewerToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "viewer-1", Set.of("VIEWER"), Duration.ofHours(1));
        String sig =
                R32PluginService.computeManifestSignatureSha256(
                        "viewer-blocked", "1.0.0", "pdf.read", List.of("pdf.read"), 64, 1000);
        CreatePluginManifestRequest req =
                new CreatePluginManifestRequest(
                        "idem-viewer",
                        "viewer-blocked",
                        "1.0.0",
                        "pdf.read",
                        List.of("pdf.read"),
                        sig,
                        64,
                        1000,
                        true);
        ResponseEntity<Object> resp403Role =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, viewerToken), "idem-viewer", req);
        assertEquals(HttpStatus.FORBIDDEN, resp403Role.getStatusCode());

        String opTokenA =
                tokenCodec.issueBearerToken(
                        TENANT_A, "op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        ResponseEntity<Object> createdA =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, opTokenA), "idem-iso-a", req);
        assertEquals(HttpStatus.CREATED, createdA.getStatusCode());
        @SuppressWarnings("unchecked")
        PluginManifestRecord recA =
                (PluginManifestRecord) ((Map<String, Object>) createdA.getBody()).get("manifest");

        // Header mismatch: token for TENANT_A with X-Tenant-Id: TENANT_B -> 403
        ResponseEntity<Object> headerMismatch =
                controller.getManifest(authedRequest("GET", TENANT_B, opTokenA), recA.id());
        assertEquals(HttpStatus.FORBIDDEN, headerMismatch.getStatusCode());

        // Valid token for TENANT_B attempting to read TENANT_A's manifest -> 404
        String opTokenB =
                tokenCodec.issueBearerToken(
                        TENANT_B, "op-b", Set.of("OPERATOR"), Duration.ofHours(1));
        ResponseEntity<Object> crossTenantRead =
                controller.getManifest(authedRequest("GET", TENANT_B, opTokenB), recA.id());
        assertEquals(HttpStatus.NOT_FOUND, crossTenantRead.getStatusCode());
    }

    @Test
    void rateLimiter_enforces429WhenTenantQuotaExceeded() {
        R32PluginService strictService = new R32PluginService(repository, Clock.systemUTC(), 2);
        R32PluginController strictController = new R32PluginController(authGuard, strictService);
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "op-rl", Set.of("OPERATOR"), Duration.ofHours(1));

        assertEquals(
                HttpStatus.OK,
                strictController
                        .listManifests(authedRequest("GET", TENANT_A, token), null, null, 10)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                strictController
                        .listManifests(authedRequest("GET", TENANT_A, token), null, null, 10)
                        .getStatusCode());

        ResponseEntity<Object> throttled =
                strictController.listManifests(
                        authedRequest("GET", TENANT_A, token), null, null, 10);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, throttled.getStatusCode());
    }

    @Test
    void usageLedgerAndSseStream_trackImmutableOperationsAndOpenStream() {
        String token =
                tokenCodec.issueBearerToken(
                        TENANT_A, "op-stream", Set.of("OPERATOR"), Duration.ofHours(1));

        ResponseEntity<Object> streamResp =
                controller.streamEvents(authedRequest("GET", TENANT_A, token));
        assertEquals(HttpStatus.OK, streamResp.getStatusCode());
        assertEquals(MediaType.TEXT_EVENT_STREAM, streamResp.getHeaders().getContentType());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());
        assertEquals(1, service.activeSubscriberCount(TENANT_A));

        List<String> perms = List.of("pdf.read", "webhook.emit");
        String sig =
                R32PluginService.computeManifestSignatureSha256(
                        "stream-hook", "1.0.0", "pdf.converted", perms, 128, 2000);
        ResponseEntity<Object> createResp =
                controller.createManifest(
                        authedRequest("POST", TENANT_A, token),
                        "idem-stream-1",
                        new CreatePluginManifestRequest(
                                "idem-stream-1",
                                "stream-hook",
                                "1.0.0",
                                "pdf.converted",
                                perms,
                                sig,
                                128,
                                2000,
                                true));
        assertEquals(HttpStatus.CREATED, createResp.getStatusCode());

        ResponseEntity<Object> usageResp =
                controller.getUsage(authedRequest("GET", TENANT_A, token), 20);
        assertEquals(HttpStatus.OK, usageResp.getStatusCode());
        UsageSummary summary = assertInstanceOf(UsageSummary.class, usageResp.getBody());
        assertEquals(TENANT_A, summary.tenantId());
        assertTrue(summary.totalEvents() >= 3L);
        assertTrue(summary.totalUnits() >= 3L);
        assertFalse(summary.recentEntries().isEmpty());
        assertTrue(summary.operationsByType().containsKey("CREATE"));
        assertTrue(summary.operationsByType().containsKey("STREAM_SUBSCRIBE"));
    }

    private static MockHttpServletRequest authedRequest(
            String method, String tenantId, String bearerToken) {
        MockHttpServletRequest request =
                new MockHttpServletRequest(
                        method,
                        "/api/v2/rj_stirling_pdf/sandboxed-plugin-marketplace-hook-runtime");
        request.addHeader("Authorization", "Bearer " + bearerToken);
        request.addHeader("X-Tenant-Id", tenantId);
        request.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return request;
    }

    private static DataSource createIsolatedH2DataSourceIfAvailable() {
        try {
            Class.forName("org.h2.Driver");
            String url =
                    "jdbc:h2:mem:r32_plugin_test_"
                            + UUID.randomUUID().toString().replace("-", "")
                            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
            return new SimpleDriverDataSource(url, "sa", "");
        } catch (ClassNotFoundException ex) {
            return null;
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
        public Connection getConnection(String username, String pwd) throws SQLException {
            return DriverManager.getConnection(url, username, pwd);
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
            throw new SQLException("Unwrap not supported");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
