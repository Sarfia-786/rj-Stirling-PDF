package stirling.software.SPDF.r41redact;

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
import stirling.software.SPDF.r41redact.R41RedactModels.CreateRedactionRequest;
import stirling.software.SPDF.r41redact.R41RedactModels.RedactionRegion;
import stirling.software.SPDF.r41redact.R41RedactModels.StreamRasterRedactionRecord;
import stirling.software.SPDF.r41redact.R41RedactModels.UpdateRedactionRequest;
import stirling.software.SPDF.r41redact.R41RedactModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R41RedactProductionTest {

    private static final String TEST_SECRET =
            "r41-redact-production-test-hmac-secret-at-least-32-chars";
    private static final String VALID_SHA = "a".repeat(64);

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R41RedactRepository repository;
    private R41RedactService service;
    private R41RedactController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r41redact_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R41RedactRepository(ds, objectMapper);
        service =
                new R41RedactService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R41RedactController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/stream-raster-redact");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listRedactions(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createRedaction(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createRedaction(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        StreamRasterRedactionRecord created = (StreamRasterRedactionRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getRedaction(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createRedaction(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-red-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        StreamRasterRedactionRecord rec = (StreamRasterRedactionRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.attestationHmac().length());

        ResponseEntity<?> r2 =
                controller.createRedaction(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-red-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateRedactionRequest mutated =
                new CreateRedactionRequest(
                        null,
                        "contract-v2.pdf",
                        VALID_SHA,
                        "RASTER_ONLY",
                        600,
                        List.of(new RedactionRegion(1, 0.1, 0.1, 0.3, 0.2)),
                        "REDACTED");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createRedaction(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-red-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidDpiShaAndBounds() {
        CreateRedactionRequest badDpi =
                new CreateRedactionRequest(
                        null,
                        "doc.pdf",
                        VALID_SHA,
                        "STREAM_AND_RASTER",
                        72,
                        List.of(new RedactionRegion(1, 0.1, 0.1, 0.2, 0.2)),
                        "REDACTED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createRedaction(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bdpi",
                                badDpi)
                        .getStatusCode());

        CreateRedactionRequest badBounds =
                new CreateRedactionRequest(
                        null,
                        "doc.pdf",
                        VALID_SHA,
                        "STREAM_AND_RASTER",
                        300,
                        List.of(new RedactionRegion(1, 0.8, 0.1, 0.5, 0.2)),
                        "REDACTED");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createRedaction(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bbounds",
                                badBounds)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        StreamRasterRedactionRecord created =
                (StreamRasterRedactionRecord)
                        controller
                                .createRedaction(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateRedaction(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateRedactionRequest(1L, null, "RASTER_ONLY", 600, null, "VERIFIED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        StreamRasterRedactionRecord v2 = (StreamRasterRedactionRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("VERIFIED", v2.status());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateRedaction(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateRedactionRequest(1L, null, null, null, null, "REVOKED"))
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
                        .deleteRedaction(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getRedaction(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R41RedactService tightSvc =
                new R41RedactService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R41RedactController tightCtrl = new R41RedactController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listRedactions(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listRedactions(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listRedactions(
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
                        .listRedactions(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R41RedactController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/irreversible-stream-raster-redact"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/stream-raster-redact"));
    }

    private CreateRedactionRequest validReq() {
        return new CreateRedactionRequest(
                null,
                "merger-agreement.pdf",
                VALID_SHA,
                "STREAM_AND_RASTER",
                300,
                List.of(new RedactionRegion(1, 0.1, 0.2, 0.4, 0.1)),
                "REDACTED");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/stream-raster-redact");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path =
                "/db/migration/V43_41__create_rj_stirling_pdf_stream_raster_redactions_f41.sql";
        String sql;
        try (InputStream is = R41RedactProductionTest.class.getResourceAsStream(path)) {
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
