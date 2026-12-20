package stirling.software.SPDF.r39desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CloudEventEnvelope;
import stirling.software.SPDF.r39desktop.R39DesktopModels.CreateReleaseRequest;
import stirling.software.SPDF.r39desktop.R39DesktopModels.DesktopReleaseRecord;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UpdateReleaseRequest;
import stirling.software.SPDF.r39desktop.R39DesktopModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R39DesktopProductionTest {

    private static final String TEST_AUTH_SECRET =
            "r39-desktop-test-auth-secret-material-at-least-32-bytes";
    private static final String TEST_HMAC_SECRET =
            "r39-desktop-test-release-hmac-secret-at-least-32-bytes";
    private static final String VALID_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String UPDATED_SHA256 =
            "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae";

    private Connection keepAliveConnection;
    private PlatformTokenCodec tokenCodec;
    private R39DesktopService service;
    private R39DesktopController controller;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(
                "jdbc:h2:mem:r39desk_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        String ddl =
                Files.readString(
                        Path.of(
                                "src/main/resources/db/migration/V43_39__create_rj_stirling_pdf_desktop_releases_f39.sql"),
                        StandardCharsets.UTF_8);
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : ddl.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        ObjectMapper objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_AUTH_SECRET, objectMapper);
        PlatformAuthGuard authGuard = new PlatformAuthGuard(tokenCodec);
        R39DesktopRepository repository = new R39DesktopRepository(dataSource);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC);
        service =
                new R39DesktopService(
                        repository, objectMapper, TEST_HMAC_SECRET, fixedClock, 60, 1.0);
        controller = new R39DesktopController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    private MockHttpServletRequest authRequest(String tenantId, String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (tenantId != null) {
            request.addHeader("X-Tenant-Id", tenantId);
        }
        if (token != null) {
            request.addHeader("Authorization", "Bearer " + token);
        }
        request.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return request;
    }

    private String issueToken(String tenantId, String principalId, Set<String> roles) {
        return tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
    }

    private CreateReleaseRequest sampleCreateRequest() {
        return new CreateReleaseRequest(
                "MACOS_ARM64",
                "STABLE",
                "2.4.0",
                "macOS 14.0",
                "https://releases.stirlingpdf.com/desktop/2.4.0/Stirling-PDF-arm64.dmg",
                VALID_SHA256,
                "PUBLISHED");
    }

    @Test
    void testAuthMissingAndInvalidTokenRejected401AndRoleRejected403() {
        ResponseEntity<?> missing =
                controller.listReleases(
                        authRequest("tenant-a", null), null, null, null, null, null);
        assertEquals(401, missing.getStatusCode().value());
        assertEquals("no-store", missing.getHeaders().getCacheControl());

        ResponseEntity<?> invalid =
                controller.createRelease(
                        authRequest("tenant-a", "invalid.token.value"),
                        "idem-auth-1",
                        sampleCreateRequest());
        assertEquals(401, invalid.getStatusCode().value());

        String viewerToken = issueToken("tenant-a", "viewer-1", Set.of("VIEWER"));
        ResponseEntity<?> forbiddenWrite =
                controller.createRelease(
                        authRequest("tenant-a", viewerToken), "idem-auth-2", sampleCreateRequest());
        assertEquals(403, forbiddenWrite.getStatusCode().value());
    }

    @Test
    void testCrossTenantIsolationReturns403And404() {
        String tenantAToken = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));
        String tenantBToken = issueToken("tenant-b", "admin-b", Set.of("ADMIN"));

        ResponseEntity<?> createdResp =
                controller.createRelease(
                        authRequest("tenant-a", tenantAToken), "idem-iso-1", sampleCreateRequest());
        assertEquals(201, createdResp.getStatusCode().value());
        DesktopReleaseRecord created = (DesktopReleaseRecord) createdResp.getBody();
        assertNotNull(created);

        // Tenant mismatch header -> 403
        ResponseEntity<?> headerMismatch =
                controller.getRelease(authRequest("tenant-a", tenantBToken), created.id());
        assertEquals(403, headerMismatch.getStatusCode().value());

        // Tenant B querying tenant A's release with tenant-b header -> 404
        ResponseEntity<?> crossTenantGet =
                controller.getRelease(authRequest("tenant-b", tenantBToken), created.id());
        assertEquals(404, crossTenantGet.getStatusCode().value());

        // Tenant B deleting tenant A's release -> 404
        ResponseEntity<?> crossTenantDelete =
                controller.deleteRelease(authRequest("tenant-b", tenantBToken), created.id());
        assertEquals(404, crossTenantDelete.getStatusCode().value());
    }

    @Test
    void testCreateReleaseComputesSha256AndHmacSeal() {
        String token = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));
        ResponseEntity<?> resp =
                controller.createRelease(
                        authRequest("tenant-a", token), "idem-seal-1", sampleCreateRequest());
        assertEquals(201, resp.getStatusCode().value());
        assertEquals("\"1\"", resp.getHeaders().getFirst(HttpHeaders.ETAG));
        assertEquals("no-store", resp.getHeaders().getCacheControl());
        assertEquals("false", resp.getHeaders().getFirst("X-Idempotency-Replayed"));

        DesktopReleaseRecord record = (DesktopReleaseRecord) resp.getBody();
        assertNotNull(record);
        assertEquals(64, record.payloadSha256().length());
        assertEquals(64, record.signatureHmac().length());
        assertTrue(service.verifySignature(record));

        DesktopReleaseRecord tampered =
                new DesktopReleaseRecord(
                        record.id(),
                        record.tenantId(),
                        record.idempotencyKey(),
                        record.platformTarget(),
                        record.releaseChannel(),
                        record.semver(),
                        record.minOsVersion(),
                        "https://evil.example/payload.dmg",
                        record.artifactSha256(),
                        record.signatureHmac(),
                        record.status(),
                        record.payloadSha256(),
                        record.version(),
                        record.createdBy(),
                        record.createdAt(),
                        record.updatedAt());
        assertFalse(service.verifySignature(tampered));
    }

    @Test
    void testIdempotentReplayReturns200AndPayloadMismatchReturns409() {
        String token = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));
        ResponseEntity<?> first =
                controller.createRelease(
                        authRequest("tenant-a", token), "idem-replay-1", sampleCreateRequest());
        assertEquals(201, first.getStatusCode().value());
        DesktopReleaseRecord firstRecord = (DesktopReleaseRecord) first.getBody();
        assertNotNull(firstRecord);

        ResponseEntity<?> replay =
                controller.createRelease(
                        authRequest("tenant-a", token), "idem-replay-1", sampleCreateRequest());
        assertEquals(200, replay.getStatusCode().value());
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotency-Replayed"));
        DesktopReleaseRecord replayRecord = (DesktopReleaseRecord) replay.getBody();
        assertNotNull(replayRecord);
        assertEquals(firstRecord.id(), replayRecord.id());

        CreateReleaseRequest differentPayload =
                new CreateReleaseRequest(
                        "WINDOWS_X64",
                        "STABLE",
                        "2.4.1",
                        "Windows 11",
                        "https://releases.stirlingpdf.com/desktop/2.4.1/Stirling-PDF.exe",
                        UPDATED_SHA256,
                        "STAGED");
        ResponseEntity<?> mismatch =
                controller.createRelease(
                        authRequest("tenant-a", token), "idem-replay-1", differentPayload);
        assertEquals(409, mismatch.getStatusCode().value());
    }

    @Test
    void testValidationRejectsInvalidPlatformChannelSemverUrlAndSha256() {
        String token = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));

        // Missing idempotency key -> 400
        assertEquals(
                400,
                controller
                        .createRelease(authRequest("tenant-a", token), "", sampleCreateRequest())
                        .getStatusCode()
                        .value());

        // Invalid platform -> 422
        assertEquals(
                422,
                controller
                        .createRelease(
                                authRequest("tenant-a", token),
                                "idem-v1",
                                new CreateReleaseRequest(
                                        "SOLARIS_SPARC",
                                        "STABLE",
                                        "1.0.0",
                                        "11",
                                        "https://releases.stirlingpdf.com/a.bin",
                                        VALID_SHA256,
                                        "STAGED"))
                        .getStatusCode()
                        .value());

        // Invalid channel -> 422
        assertEquals(
                422,
                controller
                        .createRelease(
                                authRequest("tenant-a", token),
                                "idem-v2",
                                new CreateReleaseRequest(
                                        "LINUX_DEB",
                                        "NIGHTLY",
                                        "1.0.0",
                                        "Ubuntu 22.04",
                                        "https://releases.stirlingpdf.com/a.deb",
                                        VALID_SHA256,
                                        "STAGED"))
                        .getStatusCode()
                        .value());

        // Invalid semver -> 422
        assertEquals(
                422,
                controller
                        .createRelease(
                                authRequest("tenant-a", token),
                                "idem-v3",
                                new CreateReleaseRequest(
                                        "LINUX_APPIMAGE",
                                        "BETA",
                                        "v1.0",
                                        "Ubuntu 22.04",
                                        "https://releases.stirlingpdf.com/a.AppImage",
                                        VALID_SHA256,
                                        "STAGED"))
                        .getStatusCode()
                        .value());

        // Non-HTTPS URL -> 422
        assertEquals(
                422,
                controller
                        .createRelease(
                                authRequest("tenant-a", token),
                                "idem-v4",
                                new CreateReleaseRequest(
                                        "WINDOWS_X64",
                                        "CANARY",
                                        "1.0.0-alpha.1",
                                        "Windows 10",
                                        "http://releases.stirlingpdf.com/a.exe",
                                        VALID_SHA256,
                                        "STAGED"))
                        .getStatusCode()
                        .value());

        // Invalid SHA-256 -> 422
        assertEquals(
                422,
                controller
                        .createRelease(
                                authRequest("tenant-a", token),
                                "idem-v5",
                                new CreateReleaseRequest(
                                        "MACOS_X64",
                                        "STABLE",
                                        "1.0.0",
                                        "macOS 13",
                                        "https://releases.stirlingpdf.com/a.dmg",
                                        "not-a-valid-sha256",
                                        "STAGED"))
                        .getStatusCode()
                        .value());
    }

    @Test
    void testOptimisticLockingPatch200AndStaleVersion409() {
        String token = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));
        DesktopReleaseRecord created =
                (DesktopReleaseRecord)
                        controller
                                .createRelease(
                                        authRequest("tenant-a", token),
                                        "idem-patch-1",
                                        sampleCreateRequest())
                                .getBody();
        assertNotNull(created);

        UpdateReleaseRequest patch =
                new UpdateReleaseRequest(
                        "macOS 15.0",
                        "https://releases.stirlingpdf.com/desktop/2.4.0/Stirling-PDF-arm64-v2.dmg",
                        UPDATED_SHA256,
                        "REVOKED",
                        null);
        ResponseEntity<?> updatedResp =
                controller.updateRelease(
                        authRequest("tenant-a", token), created.id(), "\"1\"", patch);
        assertEquals(200, updatedResp.getStatusCode().value());
        assertEquals("\"2\"", updatedResp.getHeaders().getFirst(HttpHeaders.ETAG));
        DesktopReleaseRecord updated = (DesktopReleaseRecord) updatedResp.getBody();
        assertNotNull(updated);
        assertEquals(2L, updated.version());
        assertEquals("REVOKED", updated.status());
        assertTrue(service.verifySignature(updated));

        // Stale If-Match "1" must fail with 409
        ResponseEntity<?> staleResp =
                controller.updateRelease(
                        authRequest("tenant-a", token), created.id(), "\"1\"", patch);
        assertEquals(409, staleResp.getStatusCode().value());
    }

    @Test
    void testListGetDeleteLifecycleWithoutResurrection() {
        String token = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));
        DesktopReleaseRecord created =
                (DesktopReleaseRecord)
                        controller
                                .createRelease(
                                        authRequest("tenant-a", token),
                                        "idem-life-1",
                                        sampleCreateRequest())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> listResp =
                controller.listReleases(
                        authRequest("tenant-a", token),
                        "PUBLISHED",
                        "MACOS_ARM64",
                        "STABLE",
                        10,
                        0);
        assertEquals(200, listResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> listBody = (Map<String, Object>) listResp.getBody();
        assertNotNull(listBody);
        assertEquals(1, listBody.get("count"));

        ResponseEntity<?> delResp =
                controller.deleteRelease(authRequest("tenant-a", token), created.id());
        assertEquals(204, delResp.getStatusCode().value());
        assertEquals("no-store", delResp.getHeaders().getCacheControl());

        ResponseEntity<?> getAfterDelete =
                controller.getRelease(authRequest("tenant-a", token), created.id());
        assertEquals(404, getAfterDelete.getStatusCode().value());

        ResponseEntity<?> secondDelete =
                controller.deleteRelease(authRequest("tenant-a", token), created.id());
        assertEquals(404, secondDelete.getStatusCode().value());
    }

    @Test
    void testImmutableUsageLedgerRecordsAllOperations() {
        String token = issueToken("tenant-a", "admin-a", Set.of("ADMIN"));
        DesktopReleaseRecord created =
                (DesktopReleaseRecord)
                        controller
                                .createRelease(
                                        authRequest("tenant-a", token),
                                        "idem-usage-1",
                                        sampleCreateRequest())
                                .getBody();
        assertNotNull(created);

        controller.createRelease(
                authRequest("tenant-a", token), "idem-usage-1", sampleCreateRequest());
        controller.getRelease(authRequest("tenant-a", token), created.id());
        controller.listReleases(authRequest("tenant-a", token), null, null, null, 10, 0);
        controller.deleteRelease(authRequest("tenant-a", token), created.id());

        ResponseEntity<?> usageResp = controller.getUsage(authRequest("tenant-a", token), 20);
        assertEquals(200, usageResp.getStatusCode().value());
        UsageSummaryResponse summary = (UsageSummaryResponse) usageResp.getBody();
        assertNotNull(summary);
        assertEquals("tenant-a", summary.tenantId());
        assertEquals(5L, summary.totalEvents());
        assertEquals(1L, summary.operationCounts().get("CREATE"));
        assertEquals(1L, summary.operationCounts().get("CREATE_REPLAY"));
        assertEquals(1L, summary.operationCounts().get("GET"));
        assertEquals(1L, summary.operationCounts().get("LIST"));
        assertEquals(1L, summary.operationCounts().get("DELETE"));
    }

    @Test
    void testRateLimiterReturns429AndCircuitBreakerReturns503() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r39desk_lim_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        try (Connection conn = ds.getConnection();
                Statement stmt = conn.createStatement()) {
            String ddl =
                    Files.readString(
                            Path.of(
                                    "src/main/resources/db/migration/V43_39__create_rj_stirling_pdf_desktop_releases_f39.sql"),
                            StandardCharsets.UTF_8);
            for (String statement : ddl.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }

            ObjectMapper mapper = new ObjectMapper();
            PlatformTokenCodec codec = new PlatformTokenCodec(TEST_AUTH_SECRET, mapper);
            PlatformAuthGuard guard = new PlatformAuthGuard(codec);
            Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC);
            R39DesktopService tightService =
                    new R39DesktopService(
                            new R39DesktopRepository(ds),
                            mapper,
                            TEST_HMAC_SECRET,
                            fixedClock,
                            2,
                            0.01);
            R39DesktopController tightController = new R39DesktopController(tightService, guard);
            String token =
                    codec.issueBearerToken(
                            "tenant-rl", "admin-rl", Set.of("ADMIN"), Duration.ofHours(1));

            assertEquals(
                    200,
                    tightController
                            .listReleases(authRequest("tenant-rl", token), null, null, null, 5, 0)
                            .getStatusCode()
                            .value());
            assertEquals(
                    200,
                    tightController
                            .listReleases(authRequest("tenant-rl", token), null, null, null, 5, 0)
                            .getStatusCode()
                            .value());
            assertEquals(
                    429,
                    tightController
                            .listReleases(authRequest("tenant-rl", token), null, null, null, 5, 0)
                            .getStatusCode()
                            .value());

            // Circuit breaker opens after 5 failures within 30s
            String cbToken = issueToken("tenant-cb", "admin-cb", Set.of("ADMIN"));
            for (int i = 0; i < 5; i++) {
                service.recordTenantFailure("tenant-cb");
            }
            ResponseEntity<?> cbResp =
                    controller.listReleases(
                            authRequest("tenant-cb", cbToken), null, null, null, 5, 0);
            assertEquals(503, cbResp.getStatusCode().value());
            service.resetTenantCircuit("tenant-cb");
            assertEquals(
                    200,
                    controller
                            .listReleases(authRequest("tenant-cb", cbToken), null, null, null, 5, 0)
                            .getStatusCode()
                            .value());
        }
    }

    @Test
    void testCloudEventsSseAndDualRouteMapping() {
        RequestMapping mapping = R39DesktopController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = List.of(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/standalone-desktop-application"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/desktop-app"));

        String token = issueToken("tenant-sse", "admin-sse", Set.of("ADMIN"));
        ResponseEntity<?> sseResp = controller.streamEvents(authRequest("tenant-sse", token));
        assertEquals(200, sseResp.getStatusCode().value());
        assertEquals("no-store", sseResp.getHeaders().getCacheControl());
        assertTrue(sseResp.getBody() instanceof SseEmitter);

        controller.createRelease(
                authRequest("tenant-sse", token), "idem-sse-1", sampleCreateRequest());
        List<CloudEventEnvelope> events = service.getRecentEvents("tenant-sse");
        assertEquals(1, events.size());
        CloudEventEnvelope env = events.get(0);
        assertEquals("1.0", env.specversion());
        assertEquals(R39DesktopService.EVENT_SOURCE, env.source());
        assertEquals(R39DesktopService.EVENT_RELEASE_CREATED, env.type());
        assertEquals("application/json", env.datacontenttype());
    }
}
