package stirling.software.SPDF.r29voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r29voice.R29VoiceModels.CloudEventEnvelope;
import stirling.software.SPDF.r29voice.R29VoiceModels.CreateVoiceJobRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.UpdateVoiceJobRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.UsageLedgerRecord;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceCommandRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceCommandResult;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceJobRecord;

import tools.jackson.databind.ObjectMapper;

class R29VoiceProductionTest {

    private static final String TEST_SECRET = "r43-f29-production-hmac-secret-key-2026-verify";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R29VoiceRepository repository;
    private R29VoiceService service;
    private R29VoiceController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec = new PlatformTokenCodec(TEST_SECRET, objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R29VoiceRepository(null, objectMapper);
        service = new R29VoiceService(repository);
        controller = new R29VoiceController(service, authGuard);
    }

    private MockHttpServletRequest authenticatedRequest(
            String method, String uri, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Correlation-Id", "corr-" + tenantId + "-" + principalId);
        return req;
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeadersWith401() {
        MockHttpServletRequest unauthReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/voice-tts");
        ResponseEntity<Map<String, Object>> unauthRes = controller.listJobs(unauthReq);
        assertEquals(401, unauthRes.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_UNAUTHENTICATED, unauthRes.getBody().get("code"));
        assertTrue(unauthRes.getHeaders().getCacheControl().contains("no-store"));

        MockHttpServletRequest spoofedReq =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/voice-tts");
        spoofedReq.addHeader("X-User-Id", "spoofed-admin");
        spoofedReq.addHeader("X-Roles", "ADMIN,OWNER");
        spoofedReq.addHeader("X-Tenant-Id", "tenant-alpha");

        CreateVoiceJobRequest body =
                new CreateVoiceJobRequest("Hello world", "en-US", null, 1.0, false, null);
        ResponseEntity<Map<String, Object>> spoofedRes =
                controller.createJob(body, "idem-spoof", spoofedReq);
        assertEquals(401, spoofedRes.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_UNAUTHENTICATED, spoofedRes.getBody().get("code"));
    }

    @Test
    void enforcesCrossTenantIsolationAndViewerWrite403() {
        MockHttpServletRequest viewerReq =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-a",
                        "viewer-1",
                        Set.of("VIEWER"));
        CreateVoiceJobRequest body =
                new CreateVoiceJobRequest("Read aloud", "en-US", null, 1.0, false, null);
        ResponseEntity<Map<String, Object>> viewerWriteRes =
                controller.createJob(body, "idem-viewer-1", viewerReq);
        assertEquals(403, viewerWriteRes.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, viewerWriteRes.getBody().get("code"));

        MockHttpServletRequest crossTenantHeaderReq =
                authenticatedRequest(
                        "GET",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-a",
                        "op-1",
                        Set.of("OPERATOR"));
        crossTenantHeaderReq.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<Map<String, Object>> mismatchRes = controller.listJobs(crossTenantHeaderReq);
        assertEquals(403, mismatchRes.getStatusCode().value());
        assertEquals(
                PlatformAuthGuard.CODE_TENANT_HEADER_MISMATCH, mismatchRes.getBody().get("code"));

        MockHttpServletRequest tenantAOwner =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-a",
                        "op-a",
                        Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> created =
                controller.createJob(body, "idem-tenant-a", tenantAOwner);
        assertEquals(201, created.getStatusCode().value());
        VoiceJobRecord jobA = (VoiceJobRecord) created.getBody().get("job");

        MockHttpServletRequest tenantBOwner =
                authenticatedRequest(
                        "GET",
                        "/api/v2/rj_stirling_pdf/voice-tts/" + jobA.id(),
                        "tenant-b",
                        "op-b",
                        Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> crossTenantRead =
                controller.getJob(jobA.id(), tenantBOwner);
        assertEquals(404, crossTenantRead.getStatusCode().value());
    }

    @Test
    void rejectsInvalidLocaleAndOutOfRangeSpeedWith400() {
        MockHttpServletRequest req =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-val",
                        "editor-1",
                        Set.of("EDITOR"));

        CreateVoiceJobRequest badLocale =
                new CreateVoiceJobRequest("Testing locale", "zz-INVALID", null, 1.0, false, null);
        ResponseEntity<Map<String, Object>> badLocaleRes =
                controller.createJob(badLocale, "idem-bad-locale", req);
        assertEquals(400, badLocaleRes.getStatusCode().value());
        assertEquals(R29VoiceService.CODE_INVALID_LOCALE, badLocaleRes.getBody().get("code"));

        CreateVoiceJobRequest tooSlow =
                new CreateVoiceJobRequest("Testing speed", "hi-IN", null, 0.25, false, null);
        ResponseEntity<Map<String, Object>> slowRes =
                controller.createJob(tooSlow, "idem-slow", req);
        assertEquals(400, slowRes.getStatusCode().value());
        assertEquals(R29VoiceService.CODE_INVALID_SPEED_RATE, slowRes.getBody().get("code"));

        CreateVoiceJobRequest tooFast =
                new CreateVoiceJobRequest("Testing speed", "pa-IN", null, 2.5, false, null);
        ResponseEntity<Map<String, Object>> fastRes =
                controller.createJob(tooFast, "idem-fast", req);
        assertEquals(400, fastRes.getStatusCode().value());
        assertEquals(R29VoiceService.CODE_INVALID_SPEED_RATE, fastRes.getBody().get("code"));
    }

    @Test
    void producesDeterministicSha256AudioManifestAndScalesDuration() {
        MockHttpServletRequest req =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-hash",
                        "op-1",
                        Set.of("OPERATOR"));

        CreateVoiceJobRequest first =
                new CreateVoiceJobRequest(
                        "Quarterly compliance summary for PDF narration.",
                        "ja-JP",
                        "neural-ja-jp-nanami",
                        1.0,
                        false,
                        null);
        CreateVoiceJobRequest identical =
                new CreateVoiceJobRequest(
                        "Quarterly compliance summary for PDF narration.",
                        "ja-JP",
                        "neural-ja-jp-nanami",
                        1.0,
                        false,
                        null);
        CreateVoiceJobRequest faster =
                new CreateVoiceJobRequest(
                        "Quarterly compliance summary for PDF narration.",
                        "ja-JP",
                        "neural-ja-jp-nanami",
                        2.0,
                        false,
                        null);

        VoiceJobRecord job1 =
                (VoiceJobRecord)
                        controller.createJob(first, "idem-hash-1", req).getBody().get("job");
        VoiceJobRecord job2 =
                (VoiceJobRecord)
                        controller.createJob(identical, "idem-hash-2", req).getBody().get("job");
        VoiceJobRecord jobFast =
                (VoiceJobRecord)
                        controller.createJob(faster, "idem-hash-3", req).getBody().get("job");

        assertEquals(64, job1.audioSha256().length());
        assertEquals(job1.audioSha256(), job2.audioSha256());
        assertEquals(job1.durationMs(), job2.durationMs());
        assertNotEquals(job1.audioSha256(), jobFast.audioSha256());
        assertTrue(jobFast.durationMs() < job1.durationMs());
    }

    @Test
    void parsesAllVoiceCommandIntentsAndUnknownWithConfidence() {
        MockHttpServletRequest req =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts/command",
                        "tenant-cmd",
                        "op-1",
                        Set.of("OPERATOR"));

        VoiceCommandResult merge =
                (VoiceCommandResult)
                        controller
                                .parseCommand(
                                        new VoiceCommandRequest(
                                                "Merge these two PDF documents together", "en-US"),
                                        req)
                                .getBody()
                                .get("result");
        assertEquals("MERGE_PDF", merge.intent());
        assertTrue(merge.confidence() >= 0.8);

        VoiceCommandResult split =
                (VoiceCommandResult)
                        controller
                                .parseCommand(
                                        new VoiceCommandRequest(
                                                "Split pages 2-5 from this PDF", "en-GB"),
                                        req)
                                .getBody()
                                .get("result");
        assertEquals("SPLIT_PDF", split.intent());
        assertEquals("2-5", split.parameters().get("pages"));

        VoiceCommandResult rotate =
                (VoiceCommandResult)
                        controller
                                .parseCommand(
                                        new VoiceCommandRequest(
                                                "Rotate page 180 degrees counterclockwise",
                                                "es-ES"),
                                        req)
                                .getBody()
                                .get("result");
        assertEquals("ROTATE_PAGE", rotate.intent());
        assertEquals("180", rotate.parameters().get("degrees"));
        assertEquals("COUNTERCLOCKWISE", rotate.parameters().get("direction"));

        VoiceCommandResult redact =
                (VoiceCommandResult)
                        controller
                                .parseCommand(
                                        new VoiceCommandRequest(
                                                "Redact all SSN and personal PII in this document",
                                                "fr-FR"),
                                        req)
                                .getBody()
                                .get("result");
        assertEquals("REDACT_PII", redact.intent());
        assertEquals("SSN", redact.parameters().get("target"));

        VoiceCommandResult pdfa =
                (VoiceCommandResult)
                        controller
                                .parseCommand(
                                        new VoiceCommandRequest(
                                                "Export document as archival PDF/A-3b", "de-DE"),
                                        req)
                                .getBody()
                                .get("result");
        assertEquals("EXPORT_PDFA", pdfa.intent());
        assertEquals("PDF/A-3b", pdfa.parameters().get("conformance"));

        VoiceCommandResult unknown =
                (VoiceCommandResult)
                        controller
                                .parseCommand(
                                        new VoiceCommandRequest(
                                                "Play some background jazz music", "ar-SA"),
                                        req)
                                .getBody()
                                .get("result");
        assertEquals("UNKNOWN", unknown.intent());
        assertTrue(unknown.confidence() < 0.3);
    }

    @Test
    void enforcesIdempotencyReplay200AndDivergentPayload409() {
        MockHttpServletRequest req =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-idem",
                        "op-1",
                        Set.of("OPERATOR"));

        CreateVoiceJobRequest initialBody =
                new CreateVoiceJobRequest("Read section one.", "en-US", null, 1.2, false, null);
        ResponseEntity<Map<String, Object>> firstRes =
                controller.createJob(initialBody, "idem-key-100", req);
        assertEquals(201, firstRes.getStatusCode().value());
        assertEquals(false, firstRes.getBody().get("replayed"));
        VoiceJobRecord firstJob = (VoiceJobRecord) firstRes.getBody().get("job");
        CloudEventEnvelope firstEvent = (CloudEventEnvelope) firstRes.getBody().get("event");
        assertEquals(R29VoiceModels.CLOUD_EVENT_TYPE, firstEvent.type());
        assertEquals("1.0", firstEvent.specversion());

        ResponseEntity<Map<String, Object>> replayRes =
                controller.createJob(initialBody, "idem-key-100", req);
        assertEquals(200, replayRes.getStatusCode().value());
        assertEquals(true, replayRes.getBody().get("replayed"));
        VoiceJobRecord replayedJob = (VoiceJobRecord) replayRes.getBody().get("job");
        assertEquals(firstJob.id(), replayedJob.id());

        CreateVoiceJobRequest divergentBody =
                new CreateVoiceJobRequest(
                        "Different payload text.", "en-US", null, 1.2, false, null);
        ResponseEntity<Map<String, Object>> conflictRes =
                controller.createJob(divergentBody, "idem-key-100", req);
        assertEquals(409, conflictRes.getStatusCode().value());
        assertEquals(
                R29VoiceRepository.CODE_IDEMPOTENCY_CONFLICT, conflictRes.getBody().get("code"));
    }

    @Test
    void enforcesOptimisticLockingVersion409() {
        MockHttpServletRequest req =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-lock",
                        "editor-1",
                        Set.of("EDITOR"));

        VoiceJobRecord created =
                (VoiceJobRecord)
                        controller
                                .createJob(
                                        new CreateVoiceJobRequest(
                                                "Initial narration",
                                                "en-US",
                                                null,
                                                1.0,
                                                false,
                                                null),
                                        "idem-lock-1",
                                        req)
                                .getBody()
                                .get("job");
        assertEquals(1L, created.version());

        ResponseEntity<Map<String, Object>> patchOk =
                controller.updateJob(
                        created.id(),
                        new UpdateVoiceJobRequest(
                                "Updated narration",
                                "en-GB",
                                null,
                                1.25,
                                true,
                                null,
                                "COMPLETED",
                                1L),
                        req);
        assertEquals(200, patchOk.getStatusCode().value());
        VoiceJobRecord updated = (VoiceJobRecord) patchOk.getBody().get("job");
        assertEquals(2L, updated.version());
        assertEquals("COMPLETED", updated.status());
        assertEquals("en-GB", updated.locale());

        ResponseEntity<Map<String, Object>> stalePatch =
                controller.updateJob(
                        created.id(),
                        new UpdateVoiceJobRequest(
                                "Stale write", null, null, null, null, null, null, 1L),
                        req);
        assertEquals(409, stalePatch.getStatusCode().value());
        assertEquals(R29VoiceRepository.CODE_VERSION_CONFLICT, stalePatch.getBody().get("code"));
    }

    @Test
    void cascadingDeleteRemovesJobAndEventsWhilePreservingImmutableUsageLedger() {
        MockHttpServletRequest req =
                authenticatedRequest(
                        "POST",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-cascade",
                        "admin-1",
                        Set.of("ADMIN"));

        VoiceJobRecord created =
                (VoiceJobRecord)
                        controller
                                .createJob(
                                        new CreateVoiceJobRequest(
                                                "Audit preserved text",
                                                "hi-IN",
                                                null,
                                                1.0,
                                                false,
                                                null),
                                        "idem-cascade-1",
                                        req)
                                .getBody()
                                .get("job");

        assertFalse(repository.findEventsByJobId("tenant-cascade", created.id()).isEmpty());

        ResponseEntity<Map<String, Object>> deleteRes = controller.deleteJob(created.id(), req);
        assertEquals(200, deleteRes.getStatusCode().value());
        assertEquals(true, deleteRes.getBody().get("deleted"));

        assertTrue(repository.findById("tenant-cascade", created.id()).isEmpty());
        assertTrue(repository.findEventsByJobId("tenant-cascade", created.id()).isEmpty());

        ResponseEntity<Map<String, Object>> usageRes = controller.listUsage(req);
        assertEquals(200, usageRes.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> usageItems =
                (List<UsageLedgerRecord>) usageRes.getBody().get("items");
        assertEquals(1, usageItems.size());
        assertEquals(created.id(), usageItems.get(0).jobId());
        assertEquals("TTS_SYNTHESIS", usageItems.get(0).operation());
    }

    @Test
    void enforcesPerTenantRateLimit429AndReturnsSseEmitter() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC);
        R29VoiceService tightService = new R29VoiceService(repository, fixedClock, 2.0, 0.0);
        R29VoiceController tightController = new R29VoiceController(tightService, authGuard);

        MockHttpServletRequest tenant1Req =
                authenticatedRequest(
                        "GET",
                        "/api/v2/rj_stirling_pdf/voice-tts",
                        "tenant-rate-1",
                        "op-1",
                        Set.of("OPERATOR"));
        assertEquals(200, tightController.listJobs(tenant1Req).getStatusCode().value());
        assertEquals(200, tightController.listJobs(tenant1Req).getStatusCode().value());

        ResponseEntity<Map<String, Object>> limited = tightController.listJobs(tenant1Req);
        assertEquals(429, limited.getStatusCode().value());
        assertEquals(R29VoiceService.CODE_RATE_LIMIT_EXCEEDED, limited.getBody().get("code"));
        assertEquals(true, limited.getBody().get("retryable"));

        MockHttpServletRequest tenant2StreamReq =
                authenticatedRequest(
                        "GET",
                        "/api/v2/rj_stirling_pdf/voice-tts/stream",
                        "tenant-rate-2",
                        "viewer-2",
                        Set.of("VIEWER"));
        ResponseEntity<?> streamRes = tightController.streamEvents(tenant2StreamReq);
        assertEquals(200, streamRes.getStatusCode().value());
        assertTrue(streamRes.getHeaders().getCacheControl().contains("no-store"));
        assertNotNull(streamRes.getBody());
        assertInstanceOf(SseEmitter.class, streamRes.getBody());
    }
}
