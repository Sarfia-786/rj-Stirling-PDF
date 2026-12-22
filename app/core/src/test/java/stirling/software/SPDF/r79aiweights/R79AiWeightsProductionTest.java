package stirling.software.SPDF.r79aiweights;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.CreateModelResearchRequest;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelResearchRecord;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelUsageEvent;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.StatusTransitionRequest;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.UpdateModelResearchRequest;

import tools.jackson.databind.ObjectMapper;

/**
 * Production integration tests for R43-F79 Open-Weight AI Model Research backed by real embedded H2
 * 2.4.240 and real Flyway migration SQL.
 */
class R79AiWeightsProductionTest {

    private static final String MIGRATION_PATH =
            "src/main/resources/db/migration/V43_79__create_rj_stirling_pdf_ai_model_research_f79.sql";

    private JdbcDataSource dataSource;
    private Connection keepAliveConnection;
    private PlatformTokenCodec tokenCodec;
    private R79AiWeightsRepository repository;
    private R79AiWeightsService service;
    private R79AiWeightsController controller;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "r79aiw_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        keepAliveConnection = dataSource.getConnection();
        String migrationSql = loadMigrationSql();
        try (Statement stmt = keepAliveConnection.createStatement()) {
            for (String statement : migrationSql.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        }

        ObjectMapper objectMapper = new ObjectMapper();
        byte[] authKey = "r79-test-auth-signing-key-32-bytes!".getBytes(StandardCharsets.UTF_8);
        byte[] evalKey = "r79-test-eval-signing-key-32-bytes!".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(authKey, objectMapper, Clock.systemUTC());
        PlatformAuthGuard authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R79AiWeightsRepository(dataSource);
        service = new R79AiWeightsService(repository, objectMapper, evalKey);
        controller = new R79AiWeightsController(service, authGuard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (keepAliveConnection != null && !keepAliveConnection.isClosed()) {
            keepAliveConnection.close();
        }
    }

    @Test
    void createAndReplayIsIdempotentAndAudited() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-1", Set.of("OPERATOR"), Duration.ofHours(1));
        CreateModelResearchRequest req =
                new CreateModelResearchRequest(
                        "idem-ocr-1",
                        "PaddleOCR-VL-0.9B",
                        "OCR",
                        "APACHE_2",
                        900,
                        true,
                        "BENCHMARKING");

        ResponseEntity<Map<String, Object>> first =
                controller.create(authRequest("tenant-a", token, "corr-1"), req);
        assertEquals(201, first.getStatusCode().value());
        assertEquals(Boolean.FALSE, first.getBody().get("idempotentReplay"));

        ModelResearchRecord created = (ModelResearchRecord) first.getBody().get("data");
        assertNotNull(created.id());
        assertEquals("OCR", created.taskDomain());
        assertEquals("APACHE_2", created.licenseTier());
        assertEquals(900, created.parameterCountM());
        assertEquals(64, created.evalHmac().length());
        assertEquals(64, created.payloadSha256().length());

        ResponseEntity<Map<String, Object>> replay =
                controller.create(authRequest("tenant-a", token, "corr-2"), req);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(Boolean.TRUE, replay.getBody().get("idempotentReplay"));
        assertEquals(created.id(), ((ModelResearchRecord) replay.getBody().get("data")).id());

        ResponseEntity<Map<String, Object>> conflict =
                controller.create(
                        authRequest("tenant-a", token, "corr-3"),
                        new CreateModelResearchRequest(
                                "idem-ocr-1",
                                "Different-Model",
                                "OCR",
                                "MIT",
                                1200,
                                true,
                                "BENCHMARKING"));
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.getBody().get("code"));

        ResponseEntity<Map<String, Object>> usageResp =
                controller.listUsage(authRequest("tenant-a", token, "corr-4"), created.id(), 10);
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<ModelUsageEvent> events = (List<ModelUsageEvent>) usageResp.getBody().get("items");
        assertEquals(2, events.size());
    }

    @Test
    void enforcesAuthRbacAndTenantIsolation() {
        ResponseEntity<Map<String, Object>> unauth =
                controller.list(new MockHttpServletRequest(), null, null, 20, 0);
        assertEquals(401, unauth.getStatusCode().value());

        String viewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "viewer-1", Set.of("VIEWER"), Duration.ofHours(1));
        ResponseEntity<Map<String, Object>> forbiddenWrite =
                controller.create(
                        authRequest("tenant-a", viewerToken, "corr-v"),
                        new CreateModelResearchRequest(
                                "idem-v1",
                                "DocLayNet-Small",
                                "LAYOUT_PARSE",
                                "MIT",
                                350,
                                true,
                                "BENCHMARKING"));
        assertEquals(403, forbiddenWrite.getStatusCode().value());
        assertEquals("FORBIDDEN_ROLE", forbiddenWrite.getBody().get("code"));

        String tenantAToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        String tenantBToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "op-b", Set.of("OPERATOR"), Duration.ofHours(1));

        ResponseEntity<Map<String, Object>> createdResp =
                controller.create(
                        authRequest("tenant-a", tenantAToken, "corr-a"),
                        new CreateModelResearchRequest(
                                "idem-iso-1",
                                "NER-Redactor-400M",
                                "REDACTION_NER",
                                "COMMERCIAL_OPEN",
                                400,
                                true,
                                "BENCHMARKING"));
        assertEquals(201, createdResp.getStatusCode().value());
        String modelId = ((ModelResearchRecord) createdResp.getBody().get("data")).id();

        ResponseEntity<Map<String, Object>> crossTenantRead =
                controller.getById(authRequest("tenant-b", tenantBToken, "corr-b"), modelId);
        assertEquals(404, crossTenantRead.getStatusCode().value());

        ResponseEntity<Map<String, Object>> mismatchedHeader =
                controller.getById(authRequest("tenant-b", tenantAToken, "corr-c"), modelId);
        assertEquals(403, mismatchedHeader.getStatusCode().value());
        assertEquals("TENANT_HEADER_MISMATCH", mismatchedHeader.getBody().get("code"));
    }

    @Test
    void enforcesLifecycleTransitionsAndOptimisticLocking() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "admin-1", Set.of("ADMIN"), Duration.ofHours(1));
        ResponseEntity<Map<String, Object>> createResp =
                controller.create(
                        authRequest("tenant-a", token, "corr-1"),
                        new CreateModelResearchRequest(
                                "idem-life-1",
                                "MiniSum-7B",
                                "SUMMARIZATION",
                                "APACHE_2",
                                7000,
                                true,
                                "BENCHMARKING"));
        ModelResearchRecord initial = (ModelResearchRecord) createResp.getBody().get("data");
        assertEquals(1, initial.version());

        ResponseEntity<Map<String, Object>> staleVersion =
                controller.update(
                        authRequest("tenant-a", token, "corr-2"),
                        initial.id(),
                        new UpdateModelResearchRequest(
                                "MiniSum-7B-v2", null, null, null, null, null, 99));
        assertEquals(409, staleVersion.getStatusCode().value());
        assertEquals("VERSION_CONFLICT", staleVersion.getBody().get("code"));

        ResponseEntity<Map<String, Object>> approvedResp =
                controller.transitionStatus(
                        authRequest("tenant-a", token, "corr-3"),
                        initial.id(),
                        new StatusTransitionRequest("APPROVED", 1));
        assertEquals(200, approvedResp.getStatusCode().value());
        ModelResearchRecord approved = (ModelResearchRecord) approvedResp.getBody().get("data");
        assertEquals("APPROVED", approved.status());
        assertEquals(2, approved.version());

        ResponseEntity<Map<String, Object>> archivedResp =
                controller.transitionStatus(
                        authRequest("tenant-a", token, "corr-4"),
                        initial.id(),
                        new StatusTransitionRequest("ARCHIVED", 2));
        assertEquals(200, archivedResp.getStatusCode().value());

        ResponseEntity<Map<String, Object>> invalidFromArchived =
                controller.transitionStatus(
                        authRequest("tenant-a", token, "corr-5"),
                        initial.id(),
                        new StatusTransitionRequest("APPROVED", 3));
        assertEquals(409, invalidFromArchived.getStatusCode().value());
        assertEquals("INVALID_TRANSITION", invalidFromArchived.getBody().get("code"));
    }

    @Test
    void rejectsOutOfRangeParametersAndInvalidEnums() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "op-1", Set.of("OPERATOR"), Duration.ofHours(1));

        ResponseEntity<Map<String, Object>> tooSmall =
                controller.create(
                        authRequest("tenant-a", token, "corr-1"),
                        new CreateModelResearchRequest(
                                "idem-bad-1", "Tiny", "OCR", "MIT", 0, true, "BENCHMARKING"));
        assertEquals(400, tooSmall.getStatusCode().value());

        ResponseEntity<Map<String, Object>> tooLarge =
                controller.create(
                        authRequest("tenant-a", token, "corr-2"),
                        new CreateModelResearchRequest(
                                "idem-bad-2", "Huge", "OCR", "MIT", 500_001, true, "BENCHMARKING"));
        assertEquals(400, tooLarge.getStatusCode().value());

        ResponseEntity<Map<String, Object>> badDomain =
                controller.create(
                        authRequest("tenant-a", token, "corr-3"),
                        new CreateModelResearchRequest(
                                "idem-bad-3",
                                "BadDomain",
                                "UNKNOWN",
                                "MIT",
                                100,
                                true,
                                "BENCHMARKING"));
        assertEquals(400, badDomain.getStatusCode().value());

        ResponseEntity<Map<String, Object>> badLicense =
                controller.create(
                        authRequest("tenant-a", token, "corr-4"),
                        new CreateModelResearchRequest(
                                "idem-bad-4",
                                "BadLic",
                                "OCR",
                                "PROPRIETARY",
                                100,
                                true,
                                "BENCHMARKING"));
        assertEquals(400, badLicense.getStatusCode().value());
    }

    @Test
    void deleteRemovesRecordAndCascadesUsageEvents() {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "op-1", Set.of("OPERATOR"), Duration.ofHours(1));
        ResponseEntity<Map<String, Object>> createResp =
                controller.create(
                        authRequest("tenant-a", token, "corr-1"),
                        new CreateModelResearchRequest(
                                "idem-del-1",
                                "ResearchOnly-3B",
                                "LAYOUT_PARSE",
                                "RESEARCH_ONLY",
                                3000,
                                false,
                                "BENCHMARKING"));
        ModelResearchRecord created = (ModelResearchRecord) createResp.getBody().get("data");
        assertFalse(created.localQuantized());

        ResponseEntity<Map<String, Object>> delResp =
                controller.delete(authRequest("tenant-a", token, "corr-2"), created.id());
        assertEquals(200, delResp.getStatusCode().value());
        assertEquals(Boolean.TRUE, delResp.getBody().get("deleted"));

        assertTrue(repository.findById("tenant-a", created.id()).isEmpty());
        assertTrue(repository.listUsageEvents("tenant-a", created.id(), 10).isEmpty());
    }

    private static MockHttpServletRequest authRequest(
            String tenantId, String bearerToken, String correlationId) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Tenant-Id", tenantId);
        req.addHeader("Authorization", "Bearer " + bearerToken);
        req.addHeader("X-Correlation-Id", correlationId);
        return req;
    }

    private static String loadMigrationSql() throws Exception {
        Path direct = Path.of(MIGRATION_PATH);
        if (Files.exists(direct)) {
            return Files.readString(direct, StandardCharsets.UTF_8);
        }
        Path fromRoot = Path.of("app/core", MIGRATION_PATH);
        return Files.readString(fromRoot, StandardCharsets.UTF_8);
    }
}
