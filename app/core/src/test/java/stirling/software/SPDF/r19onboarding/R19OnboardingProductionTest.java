package stirling.software.SPDF.r19onboarding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.AdvanceStageRequest;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.CreateOnboardingRequest;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingEventRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingProgressRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.TemplateStepNode;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.UsageLedgerRecord;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class R19OnboardingProductionTest {

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R19OnboardingRepository repository;
    private R19OnboardingService service;
    private R19OnboardingController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec =
                new PlatformTokenCodec(
                        "r43-f19-onboarding-test-hmac-secret-key-2026", objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R19OnboardingRepository(null, objectMapper);
        service = new R19OnboardingService(repository, objectMapper);
        controller = new R19OnboardingController(authGuard, service);
    }

    private MockHttpServletRequest authRequest(
            String tenantId, String principalId, Set<String> roles, String idempotencyKey) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofMinutes(30));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Correlation-Id", "corr-" + tenantId + "-" + principalId);
        if (idempotencyKey != null) {
            req.addHeader("Idempotency-Key", idempotencyKey);
        }
        return req;
    }

    private CreateOnboardingRequest validDagRequest() {
        List<TemplateStepNode> steps =
                List.of(
                        new TemplateStepNode(
                                "publish",
                                "Publish Workspace",
                                List.of("validate"),
                                Map.of("notify", true)),
                        new TemplateStepNode(
                                "transform_b",
                                "Normalize Tables",
                                List.of("extract"),
                                Map.of("mode", "strict")),
                        new TemplateStepNode(
                                "extract", "Extract Source PDF", List.of(), Map.of("ocr", false)),
                        new TemplateStepNode(
                                "transform_a",
                                "Map Metadata",
                                List.of("extract"),
                                Map.of("schema", "v2")),
                        new TemplateStepNode(
                                "validate",
                                "Validate Schema",
                                List.of("transform_a", "transform_b"),
                                Map.of("failFast", true)));
        return new CreateOnboardingRequest(
                "invoice-batch-template", "pdf", 12, steps, Map.of("origin", "dropzone"));
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeadersWith401() {
        MockHttpServletRequest noAuth = new MockHttpServletRequest();
        noAuth.addHeader("Idempotency-Key", "idem-unauth-1");
        ResponseEntity<Map<String, Object>> unauthResp =
                controller.createOnboarding(noAuth, validDagRequest());
        assertEquals(401, unauthResp.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", unauthResp.getBody().get("code"));
        assertTrue(
                unauthResp.getHeaders().getCacheControl() != null
                        && unauthResp.getHeaders().getCacheControl().contains("no-store"));

        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.addHeader("X-Tenant-Id", "tenant-a");
        spoofed.addHeader("X-User-Id", "admin-spoof");
        spoofed.addHeader("X-Roles", "ADMIN,OWNER");
        spoofed.addHeader("Idempotency-Key", "idem-spoof-1");
        ResponseEntity<Map<String, Object>> spoofResp =
                controller.createOnboarding(spoofed, validDagRequest());
        assertEquals(401, spoofResp.getStatusCode().value());

        MockHttpServletRequest badBearer = new MockHttpServletRequest();
        badBearer.addHeader("Authorization", "Bearer stirling_v2.invalid.signature");
        ResponseEntity<Map<String, Object>> badBearerResp = controller.listOnboarding(badBearer);
        assertEquals(401, badBearerResp.getStatusCode().value());
    }

    @Test
    void enforcesCrossTenant403AndViewerWriteRestriction403() {
        MockHttpServletRequest viewerCreate =
                authRequest("tenant-a", "user-viewer", Set.of("VIEWER"), "idem-viewer-1");
        ResponseEntity<Map<String, Object>> viewerWriteResp =
                controller.createOnboarding(viewerCreate, validDagRequest());
        assertEquals(403, viewerWriteResp.getStatusCode().value());
        assertEquals("FORBIDDEN_ROLE", viewerWriteResp.getBody().get("code"));

        MockHttpServletRequest viewerRead =
                authRequest("tenant-a", "user-viewer", Set.of("VIEWER"), null);
        ResponseEntity<Map<String, Object>> viewerReadResp = controller.listOnboarding(viewerRead);
        assertEquals(200, viewerReadResp.getStatusCode().value());

        MockHttpServletRequest mismatchedTenantHeader =
                authRequest("tenant-a", "user-editor", Set.of("EDITOR"), "idem-mismatch-1");
        mismatchedTenantHeader.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<Map<String, Object>> mismatchResp =
                controller.createOnboarding(mismatchedTenantHeader, validDagRequest());
        assertEquals(403, mismatchResp.getStatusCode().value());
        assertEquals("TENANT_HEADER_MISMATCH", mismatchResp.getBody().get("code"));

        MockHttpServletRequest tenantACreate =
                authRequest("tenant-a", "user-editor", Set.of("EDITOR"), "idem-iso-1");
        ResponseEntity<Map<String, Object>> created =
                controller.createOnboarding(tenantACreate, validDagRequest());
        assertEquals(201, created.getStatusCode().value());
        OnboardingProgressRecord rec = (OnboardingProgressRecord) created.getBody().get("record");

        MockHttpServletRequest tenantBGet =
                authRequest("tenant-b", "user-admin", Set.of("ADMIN"), null);
        ResponseEntity<Map<String, Object>> crossTenantRead =
                controller.getOnboarding(tenantBGet, rec.id());
        assertEquals(404, crossTenantRead.getStatusCode().value());
    }

    @Test
    void createsValidDagTemplateWithDeterministicOrderSha256AndCloudEvent() throws Exception {
        MockHttpServletRequest req =
                authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-dag-1");
        ResponseEntity<Map<String, Object>> resp =
                controller.createOnboarding(req, validDagRequest());

        assertEquals(201, resp.getStatusCode().value());
        assertTrue(
                resp.getHeaders().getCacheControl() != null
                        && resp.getHeaders().getCacheControl().contains("no-store"));
        assertEquals(Boolean.FALSE, resp.getBody().get("replayed"));

        OnboardingProgressRecord record = (OnboardingProgressRecord) resp.getBody().get("record");
        assertNotNull(record);
        assertEquals("DISCOVERY", record.currentStage());
        assertEquals("PDF", record.sourceFormat());
        assertEquals(1L, record.version());
        assertEquals(
                List.of("extract", "transform_a", "transform_b", "validate", "publish"),
                record.stepOrder());
        assertNotNull(record.templateSha256());
        assertEquals(64, record.templateSha256().length());
        assertTrue(record.templateSha256().matches("^[0-9a-f]{64}$"));

        OnboardingEventRecord event = (OnboardingEventRecord) resp.getBody().get("event");
        assertNotNull(event);
        JsonNode cloudEvent = objectMapper.readTree(event.cloudEventJson());
        assertEquals("1.0", cloudEvent.path("specversion").asString());
        assertEquals(
                "com.signet.r43.zero_friction_importer_interactive_templates.v1",
                cloudEvent.path("type").asString());
        assertEquals("tenant-a", cloudEvent.path("tenantid").asString());
        assertEquals(record.id(), cloudEvent.path("subject").asString());
    }

    @Test
    void rejectsCyclicAndUnknownDependencyDagWith400() {
        CreateOnboardingRequest cyclicReq =
                new CreateOnboardingRequest(
                        "cyclic-template",
                        "CSV",
                        5,
                        List.of(
                                new TemplateStepNode(
                                        "step_a", "Step A", List.of("step_b"), Map.of()),
                                new TemplateStepNode(
                                        "step_b", "Step B", List.of("step_a"), Map.of())),
                        Map.of());
        MockHttpServletRequest req1 =
                authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-cycle-1");
        ResponseEntity<Map<String, Object>> cycleResp =
                controller.createOnboarding(req1, cyclicReq);
        assertEquals(400, cycleResp.getStatusCode().value());
        assertEquals("VALIDATION_ERROR", cycleResp.getBody().get("code"));

        CreateOnboardingRequest unknownDepReq =
                new CreateOnboardingRequest(
                        "unknown-dep-template",
                        "JSON",
                        3,
                        List.of(
                                new TemplateStepNode(
                                        "step_a", "Step A", List.of("missing_step"), Map.of())),
                        Map.of());
        MockHttpServletRequest req2 =
                authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-unknown-1");
        ResponseEntity<Map<String, Object>> unknownResp =
                controller.createOnboarding(req2, unknownDepReq);
        assertEquals(400, unknownResp.getStatusCode().value());
        assertEquals("VALIDATION_ERROR", unknownResp.getBody().get("code"));
    }

    @Test
    void enforcesProgressiveDisclosureStageTransitionsAndRejectsInvalidJump409() {
        MockHttpServletRequest createReq =
                authRequest("tenant-a", "operator-1", Set.of("OPERATOR"), "idem-stage-1");
        ResponseEntity<Map<String, Object>> created =
                controller.createOnboarding(createReq, validDagRequest());
        assertEquals(201, created.getStatusCode().value());
        OnboardingProgressRecord rec = (OnboardingProgressRecord) created.getBody().get("record");

        // Skipping DISCOVERY -> IMPORT_VALIDATED must fail with 409 INVALID_STAGE_TRANSITION
        MockHttpServletRequest skipReq =
                authRequest("tenant-a", "operator-1", Set.of("OPERATOR"), null);
        ResponseEntity<Map<String, Object>> skipResp =
                controller.advanceStage(
                        skipReq,
                        rec.id(),
                        new AdvanceStageRequest("IMPORT_VALIDATED", 1L, 12, "skip"));
        assertEquals(409, skipResp.getStatusCode().value());
        assertEquals("INVALID_STAGE_TRANSITION", skipResp.getBody().get("code"));

        // Valid step 1: DISCOVERY -> TEMPLATE_SELECTED
        ResponseEntity<Map<String, Object>> step1 =
                controller.advanceStage(
                        authRequest("tenant-a", "operator-1", Set.of("OPERATOR"), null),
                        rec.id(),
                        new AdvanceStageRequest("TEMPLATE_SELECTED", 1L, 12, "template chosen"));
        assertEquals(200, step1.getStatusCode().value());
        OnboardingProgressRecord after1 = (OnboardingProgressRecord) step1.getBody().get("record");
        assertEquals("TEMPLATE_SELECTED", after1.currentStage());
        assertEquals(2L, after1.version());

        // Backward transition TEMPLATE_SELECTED -> DISCOVERY must fail with 409
        ResponseEntity<Map<String, Object>> backResp =
                controller.advanceStage(
                        authRequest("tenant-a", "operator-1", Set.of("OPERATOR"), null),
                        rec.id(),
                        new AdvanceStageRequest("DISCOVERY", 2L, 12, "rollback"));
        assertEquals(409, backResp.getStatusCode().value());
        assertEquals("INVALID_STAGE_TRANSITION", backResp.getBody().get("code"));

        // Valid step 2: TEMPLATE_SELECTED -> IMPORT_VALIDATED
        ResponseEntity<Map<String, Object>> step2 =
                controller.advanceStage(
                        authRequest("tenant-a", "operator-1", Set.of("OPERATOR"), null),
                        rec.id(),
                        new AdvanceStageRequest("IMPORT_VALIDATED", 2L, 15, "validated"));
        assertEquals(200, step2.getStatusCode().value());
        OnboardingProgressRecord after2 = (OnboardingProgressRecord) step2.getBody().get("record");
        assertEquals("IMPORT_VALIDATED", after2.currentStage());
        assertEquals(3L, after2.version());
        assertEquals(15, after2.importedItemCount());

        // Valid step 3: IMPORT_VALIDATED -> COMPLETED
        ResponseEntity<Map<String, Object>> step3 =
                controller.advanceStage(
                        authRequest("tenant-a", "operator-1", Set.of("OPERATOR"), null),
                        rec.id(),
                        new AdvanceStageRequest("COMPLETED", 3L, 15, "done"));
        assertEquals(200, step3.getStatusCode().value());
        OnboardingProgressRecord after3 = (OnboardingProgressRecord) step3.getBody().get("record");
        assertEquals("COMPLETED", after3.currentStage());
        assertEquals(4L, after3.version());
    }

    @Test
    void supportsIdempotentReplay200AndRejectsDivergentPayload409() {
        CreateOnboardingRequest payload = validDagRequest();
        ResponseEntity<Map<String, Object>> first =
                controller.createOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-replay-42"),
                        payload);
        assertEquals(201, first.getStatusCode().value());
        OnboardingProgressRecord firstRec =
                (OnboardingProgressRecord) first.getBody().get("record");

        ResponseEntity<Map<String, Object>> replay =
                controller.createOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-replay-42"),
                        payload);
        assertEquals(200, replay.getStatusCode().value());
        assertEquals(Boolean.TRUE, replay.getBody().get("replayed"));
        OnboardingProgressRecord replayRec =
                (OnboardingProgressRecord) replay.getBody().get("record");
        assertEquals(firstRec.id(), replayRec.id());

        CreateOnboardingRequest divergent =
                new CreateOnboardingRequest(
                        "different-template-key",
                        "PDF",
                        99,
                        payload.steps(),
                        Map.of("origin", "api"));
        ResponseEntity<Map<String, Object>> conflict =
                controller.createOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-replay-42"),
                        divergent);
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.getBody().get("code"));
    }

    @Test
    void enforcesOptimisticLockingOnStageAdvanceWith409() {
        ResponseEntity<Map<String, Object>> created =
                controller.createOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-lock-1"),
                        validDagRequest());
        OnboardingProgressRecord rec = (OnboardingProgressRecord) created.getBody().get("record");

        ResponseEntity<Map<String, Object>> advance1 =
                controller.advanceStage(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), null),
                        rec.id(),
                        new AdvanceStageRequest("TEMPLATE_SELECTED", 1L, 12, null));
        assertEquals(200, advance1.getStatusCode().value());

        // Stale writer still supplying expectedVersion=1 must receive 409 VERSION_CONFLICT
        ResponseEntity<Map<String, Object>> stale =
                controller.advanceStage(
                        authRequest("tenant-a", "editor-2", Set.of("EDITOR"), null),
                        rec.id(),
                        new AdvanceStageRequest("IMPORT_VALIDATED", 1L, 12, null));
        assertEquals(409, stale.getStatusCode().value());
        assertEquals("VERSION_CONFLICT", stale.getBody().get("code"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cascadesEventDeleteWhilePreservingImmutableUsageLedger() {
        ResponseEntity<Map<String, Object>> created =
                controller.createOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), "idem-del-1"),
                        validDagRequest());
        OnboardingProgressRecord rec = (OnboardingProgressRecord) created.getBody().get("record");

        controller.advanceStage(
                authRequest("tenant-a", "editor-1", Set.of("EDITOR"), null),
                rec.id(),
                new AdvanceStageRequest("TEMPLATE_SELECTED", 1L, 12, "selected"));

        assertEquals(2, repository.findEventsByOnboardingId("tenant-a", rec.id()).size());

        ResponseEntity<Map<String, Object>> deleted =
                controller.deleteOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), null), rec.id());
        assertEquals(200, deleted.getStatusCode().value());
        assertEquals(Boolean.TRUE, deleted.getBody().get("deleted"));

        // Session and its events are gone (cascaded)
        ResponseEntity<Map<String, Object>> afterDeleteGet =
                controller.getOnboarding(
                        authRequest("tenant-a", "editor-1", Set.of("EDITOR"), null), rec.id());
        assertEquals(404, afterDeleteGet.getStatusCode().value());
        assertTrue(repository.findEventsByOnboardingId("tenant-a", rec.id()).isEmpty());

        // Immutable usage ledger retains CREATE, ADVANCE_STAGE, and DELETE records
        ResponseEntity<Map<String, Object>> usageResp =
                controller.getUsage(authRequest("tenant-a", "viewer-1", Set.of("VIEWER"), null));
        assertEquals(200, usageResp.getStatusCode().value());
        List<UsageLedgerRecord> entries =
                (List<UsageLedgerRecord>) usageResp.getBody().get("entries");
        assertEquals(3, entries.size());
        assertTrue(entries.stream().anyMatch(e -> "CREATE".equals(e.operation())));
        assertTrue(
                entries.stream()
                        .anyMatch(e -> "ADVANCE_STAGE:TEMPLATE_SELECTED".equals(e.operation())));
        assertTrue(entries.stream().anyMatch(e -> "DELETE".equals(e.operation())));
        assertTrue(entries.stream().allMatch(e -> e.latencyMs() >= 0L));
    }

    @Test
    void enforcesPerTenantRateLimitWith429WithoutAffectingOtherTenants() {
        R19OnboardingService tightRateService =
                new R19OnboardingService(repository, objectMapper, Clock.systemUTC(), 2.0, 0.0);
        R19OnboardingController tightController =
                new R19OnboardingController(authGuard, tightRateService);

        assertEquals(
                200,
                tightController
                        .listOnboarding(authRequest("tenant-rl", "u1", Set.of("VIEWER"), null))
                        .getStatusCode()
                        .value());
        assertEquals(
                200,
                tightController
                        .listOnboarding(authRequest("tenant-rl", "u1", Set.of("VIEWER"), null))
                        .getStatusCode()
                        .value());

        ResponseEntity<Map<String, Object>> limited =
                tightController.listOnboarding(
                        authRequest("tenant-rl", "u1", Set.of("VIEWER"), null));
        assertEquals(429, limited.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", limited.getBody().get("code"));
        assertNotNull(limited.getHeaders().getFirst("Retry-After"));

        // Independent tenant still has its own token bucket
        ResponseEntity<Map<String, Object>> otherTenant =
                tightController.listOnboarding(
                        authRequest("tenant-other", "u2", Set.of("VIEWER"), null));
        assertEquals(200, otherTenant.getStatusCode().value());
    }

    @Test
    void opensAuthenticatedSseStreamEmitterAndRejectsUnauthenticatedStream() {
        ResponseEntity<?> unauthStream = controller.streamEvents(new MockHttpServletRequest());
        assertEquals(401, unauthStream.getStatusCode().value());

        MockHttpServletRequest authReq =
                authRequest("tenant-a", "viewer-1", Set.of("VIEWER"), null);
        ResponseEntity<?> streamResp = controller.streamEvents(authReq);
        assertEquals(200, streamResp.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, streamResp.getHeaders().getContentType());
        assertTrue(
                streamResp.getHeaders().getCacheControl() != null
                        && streamResp.getHeaders().getCacheControl().contains("no-store"));
        assertInstanceOf(SseEmitter.class, streamResp.getBody());
        assertFalse(streamResp.getBody() == null);
    }
}
