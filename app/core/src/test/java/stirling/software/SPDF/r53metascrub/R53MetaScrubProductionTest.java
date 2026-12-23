package stirling.software.SPDF.r53metascrub;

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
import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.CreateMetaScrubRequest;
import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.MetaScrubRecord;
import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.UpdateMetaScrubRequest;
import stirling.software.SPDF.r53metascrub.R53MetaScrubModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

class R53MetaScrubProductionTest {

    private static final String TEST_SECRET =
            "r53-meta-scrub-production-test-hmac-secret-at-least-32-chars";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R53MetaScrubRepository repository;
    private R53MetaScrubService service;
    private R53MetaScrubController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r53scrub_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R53MetaScrubRepository(ds);
        service =
                new R53MetaScrubService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        60,
                        Duration.ofMinutes(1));
        controller = new R53MetaScrubController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/metadata-scrub");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listScrubPolicies(unauth, null, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createScrubPolicy(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createScrubPolicy(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        MetaScrubRecord created = (MetaScrubRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getScrubPolicy(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createScrubPolicy(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-scb-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        MetaScrubRecord rec = (MetaScrubRecord) r1.getBody();
        assertNotNull(rec);
        assertEquals(64, rec.scrubProofHmac().length());

        ResponseEntity<?> r2 =
                controller.createScrubPolicy(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-scb-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateMetaScrubRequest mutated =
                new CreateMetaScrubRequest(
                        null, "Different Profile", true, true, false, false, "STANDARD", "ACTIVE");
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createScrubPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-scb-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsInvalidScrubLevel() {
        CreateMetaScrubRequest badLvl =
                new CreateMetaScrubRequest(
                        null, "Bad Level", true, true, true, true, "ULTRA_MAX", "ACTIVE");
        assertEquals(
                HttpStatus.UNPROCESSABLE_CONTENT,
                controller
                        .createScrubPolicy(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bl",
                                badLvl)
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchUsageAndDeleteLifecycle() {
        MetaScrubRecord created =
                (MetaScrubRecord)
                        controller
                                .createScrubPolicy(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        ResponseEntity<?> patched =
                controller.updateScrubPolicy(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateMetaScrubRequest(
                                1L,
                                "Forensic Zero Policy",
                                true,
                                true,
                                true,
                                true,
                                "FORENSIC_ZERO",
                                "VERIFIED"));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        MetaScrubRecord v2 = (MetaScrubRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2L, v2.version());
        assertEquals("FORENSIC_ZERO", v2.scrubLevel());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateScrubPolicy(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateMetaScrubRequest(
                                        1L, "Stale", null, null, null, null, null, null))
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
                        .deleteScrubPolicy(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getScrubPolicy(
                                authed("GET", "tenant-a", "admin-1", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void rateLimiterCircuitBreakerSseAndDualRoutes() {
        R53MetaScrubService tightSvc =
                new R53MetaScrubService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET,
                        2,
                        Duration.ofMinutes(1));
        R53MetaScrubController tightCtrl = new R53MetaScrubController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listScrubPolicies(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listScrubPolicies(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listScrubPolicies(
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
                        .listScrubPolicies(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")),
                                null,
                                null,
                                null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R53MetaScrubController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/metadata-xmp-js-embedded-file-scrub"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/metadata-scrub"));
    }

    private CreateMetaScrubRequest validReq() {
        return new CreateMetaScrubRequest(
                null, "M&A External Release Scrub", true, true, true, false, "PARANOID", "ACTIVE");
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/metadata-scrub");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_53__create_rj_stirling_pdf_metadata_scrubs_f53.sql";
        String sql;
        try (InputStream is = R53MetaScrubProductionTest.class.getResourceAsStream(path)) {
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
