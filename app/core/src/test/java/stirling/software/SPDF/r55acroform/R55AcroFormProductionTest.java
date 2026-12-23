package stirling.software.SPDF.r55acroform;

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
import stirling.software.SPDF.r55acroform.R55AcroFormModels.AcroFormTemplateRecord;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.CreateAcroFormRequest;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.FlattenMode;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.FormStatus;
import stirling.software.SPDF.r55acroform.R55AcroFormModels.UpdateAcroFormRequest;

import tools.jackson.databind.ObjectMapper;

class R55AcroFormProductionTest {

    private static final String TEST_SECRET =
            "r55-acroform-production-test-hmac-secret-at-least-32-chars";
    private static final String VALID_SCHEMA_SHA256 =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String ALT_SCHEMA_SHA256 =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R55AcroFormRepository repository;
    private R55AcroFormService service;
    private R55AcroFormController controller;
    private Connection keepAliveConnection;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:r55acro_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        keepAliveConnection = ds.getConnection();
        applyMigration(keepAliveConnection);

        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R55AcroFormRepository(ds);
        service =
                new R55AcroFormService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        60.0,
                        10.0);
        controller = new R55AcroFormController(service, authGuard);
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
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/acroform-builder");
        assertEquals(
                HttpStatus.UNAUTHORIZED,
                controller.listTemplates(unauth, null, null).getStatusCode());

        assertEquals(
                HttpStatus.FORBIDDEN,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "viewer-1", Set.of("VIEWER")),
                                "idem-v",
                                validReq())
                        .getStatusCode());

        ResponseEntity<?> createdResp =
                controller.createTemplate(
                        authed("POST", "tenant-a", "op-a", Set.of("OPERATOR")),
                        "idem-iso-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, createdResp.getStatusCode());
        AcroFormTemplateRecord created = (AcroFormTemplateRecord) createdResp.getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTemplate(
                                authed("GET", "tenant-b", "admin-b", Set.of("ADMIN")), created.id())
                        .getStatusCode());
    }

    @Test
    void createIdempotencyReplayAndConflictEnforced() {
        ResponseEntity<?> r1 =
                controller.createTemplate(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-af-1",
                        validReq());
        assertEquals(HttpStatus.CREATED, r1.getStatusCode());
        assertEquals("false", r1.getHeaders().getFirst("X-Idempotency-Replayed"));

        ResponseEntity<?> r2 =
                controller.createTemplate(
                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                        "idem-af-1",
                        validReq());
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals("true", r2.getHeaders().getFirst("X-Idempotency-Replayed"));

        CreateAcroFormRequest mutated =
                new CreateAcroFormRequest(
                        "tax-form-alt", 25, "FLATTEN_RASTER_LOCK", false, ALT_SCHEMA_SHA256, null);
        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-af-1",
                                mutated)
                        .getStatusCode());
    }

    @Test
    void validationRejectsOutOfRangeFieldCountAndBadSchemaHash() {
        CreateAcroFormRequest zeroFields =
                new CreateAcroFormRequest(
                        "empty-form", 0, "KEEP_INTERACTIVE", false, VALID_SCHEMA_SHA256, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-z",
                                zeroFields)
                        .getStatusCode());

        CreateAcroFormRequest tooManyFields =
                new CreateAcroFormRequest(
                        "huge-form", 501, "KEEP_INTERACTIVE", false, VALID_SCHEMA_SHA256, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-501",
                                tooManyFields)
                        .getStatusCode());

        CreateAcroFormRequest badHash =
                new CreateAcroFormRequest(
                        "bad-hash-form", 10, "FLATTEN_APPEARANCE", true, "not-a-sha256", null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bh",
                                badHash)
                        .getStatusCode());
    }

    @Test
    void validationRejectsUnsupportedFlattenModeAndMissingIdempotencyKey() {
        CreateAcroFormRequest badMode =
                new CreateAcroFormRequest(
                        "mode-form", 12, "UNKNOWN_MODE", false, VALID_SCHEMA_SHA256, null);
        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                "idem-bm",
                                badMode)
                        .getStatusCode());

        assertEquals(
                HttpStatus.BAD_REQUEST,
                controller
                        .createTemplate(
                                authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                null,
                                validReq())
                        .getStatusCode());
    }

    @Test
    void optimisticLockingPatchRecomputesHmacAndTracksUsage() {
        AcroFormTemplateRecord created =
                (AcroFormTemplateRecord)
                        controller
                                .createTemplate(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-life",
                                        validReq())
                                .getBody();
        assertNotNull(created);
        assertEquals(FormStatus.DRAFT, created.status());
        assertEquals(FlattenMode.KEEP_INTERACTIVE, created.flattenMode());

        ResponseEntity<?> patched =
                controller.updateTemplate(
                        authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                        created.id(),
                        new UpdateAcroFormRequest(
                                "w9-flattened",
                                32,
                                "FLATTEN_APPEARANCE",
                                true,
                                ALT_SCHEMA_SHA256,
                                "FLATTENED",
                                1));
        assertEquals(HttpStatus.OK, patched.getStatusCode());
        AcroFormTemplateRecord v2 = (AcroFormTemplateRecord) patched.getBody();
        assertNotNull(v2);
        assertEquals(2, v2.version());
        assertEquals(FormStatus.FLATTENED, v2.status());
        assertEquals(FlattenMode.FLATTEN_APPEARANCE, v2.flattenMode());
        assertNotEquals(created.formHmac(), v2.formHmac());

        assertEquals(
                HttpStatus.CONFLICT,
                controller
                        .updateTemplate(
                                authed("PATCH", "tenant-a", "op-1", Set.of("OPERATOR")),
                                created.id(),
                                new UpdateAcroFormRequest("stale", null, null, null, null, null, 1))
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
        AcroFormTemplateRecord created =
                (AcroFormTemplateRecord)
                        controller
                                .createTemplate(
                                        authed("POST", "tenant-a", "op-1", Set.of("OPERATOR")),
                                        "idem-del",
                                        validReq())
                                .getBody();
        assertNotNull(created);

        assertEquals(
                HttpStatus.NO_CONTENT,
                controller
                        .deleteTemplate(
                                authed("DELETE", "tenant-a", "admin-1", Set.of("ADMIN")),
                                created.id())
                        .getStatusCode());
        assertEquals(
                HttpStatus.NOT_FOUND,
                controller
                        .getTemplate(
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
        R55AcroFormService tightSvc =
                new R55AcroFormService(
                        repository,
                        objectMapper,
                        Clock.systemUTC(),
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        2.0,
                        0.0001);
        R55AcroFormController tightCtrl = new R55AcroFormController(tightSvc, authGuard);

        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTemplates(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.OK,
                tightCtrl
                        .listTemplates(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());
        assertEquals(
                HttpStatus.TOO_MANY_REQUESTS,
                tightCtrl
                        .listTemplates(
                                authed("GET", "tenant-rl", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        for (int i = 0; i < 5; i++) {
            service.recordBackendFailure("tenant-cb");
        }
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                controller
                        .listTemplates(
                                authed("GET", "tenant-cb", "op-1", Set.of("OPERATOR")), null, null)
                        .getStatusCode());

        SseEmitter emitter =
                controller.streamEvents(authed("GET", "tenant-sse", "op-1", Set.of("OPERATOR")));
        assertNotNull(emitter);

        RequestMapping mapping = R55AcroFormController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping);
        List<String> paths = Arrays.asList(mapping.value());
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/interactive-acroform-builder-flatten"));
        assertTrue(paths.contains("/api/v2/rj_stirling_pdf/acroform-builder"));
    }

    private CreateAcroFormRequest validReq() {
        return new CreateAcroFormRequest(
                "w9-interactive-2026", 18, "KEEP_INTERACTIVE", true, VALID_SCHEMA_SHA256, null);
    }

    private MockHttpServletRequest authed(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(method, "/api/v2/rj_stirling_pdf/acroform-builder");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("X-Correlation-Id", "corr-" + UUID.randomUUID());
        return req;
    }

    private static void applyMigration(Connection conn) throws IOException, SQLException {
        String path = "/db/migration/V43_55__create_rj_stirling_pdf_acroform_templates_f55.sql";
        String sql;
        try (InputStream is = R55AcroFormProductionTest.class.getResourceAsStream(path)) {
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
