package stirling.software.SPDF.r30ocr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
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
import stirling.software.SPDF.r30ocr.R30OcrModels.CloudEventEnvelope;
import stirling.software.SPDF.r30ocr.R30OcrModels.CreateOcrJobRequest;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrChunkRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.OcrJobRecord;
import stirling.software.SPDF.r30ocr.R30OcrModels.UpdateOcrJobRequest;
import stirling.software.SPDF.r30ocr.R30OcrModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

class R30OcrProductionTest {

    private static final String TENANT_A = "tenant-alpha";
    private static final String TENANT_B = "tenant-beta";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R30OcrRepository repository;
    private R30OcrService service;
    private R30OcrController controller;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec =
                new PlatformTokenCodec(
                        "r43-f30-production-test-hmac-signing-secret-32b", objectMapper);
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new R30OcrRepository();
        service =
                new R30OcrService(
                        repository,
                        objectMapper,
                        Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC),
                        50.0,
                        10.0);
        controller = new R30OcrController(authGuard, service);
    }

    private MockHttpServletRequest authedRequest(
            String method, String tenantId, String principalId, Set<String> roles) {
        String token =
                tokenCodec.issueBearerToken(tenantId, principalId, roles, Duration.ofHours(1));
        MockHttpServletRequest req =
                new MockHttpServletRequest(
                        method, "/api/v2/rj_stirling_pdf/r34-neural-ocr-r43-attachment-ingestion");
        req.addHeader("Authorization", "Bearer " + token);
        req.addHeader("X-Tenant-Id", tenantId);
        return req;
    }

    @Test
    void rejectsUnauthenticatedAndSpoofedHeadersWith401() {
        MockHttpServletRequest req =
                new MockHttpServletRequest("POST", "/api/v2/rj_stirling_pdf/ocr-attachments");
        req.addHeader("X-User-Id", "spoofed-admin");
        req.addHeader("X-Roles", "ADMIN,OWNER");
        req.addHeader("X-Tenant-Id", TENANT_A);

        CreateOcrJobRequest payload =
                new CreateOcrJobRequest(
                        "invoice.pdf", "application/pdf", 1024L, "eng", null, "Sample text", null);

        ResponseEntity<Map<String, Object>> resp =
                controller.createJob(req, "idem-unauth", payload);
        assertEquals(401, resp.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_UNAUTHENTICATED, resp.getBody().get("code"));
        assertTrue(resp.getHeaders().getCacheControl().contains("no-store"));
    }

    @Test
    void rejectsCrossTenantHeaderAndViewerWriteWith403() {
        // Cross-tenant header mismatch -> 403
        String tenantAToken =
                tokenCodec.issueBearerToken(
                        TENANT_A, "user-a", Set.of("OPERATOR"), Duration.ofHours(1));
        MockHttpServletRequest crossTenantReq =
                new MockHttpServletRequest("GET", "/api/v2/rj_stirling_pdf/ocr-attachments");
        crossTenantReq.addHeader("Authorization", "Bearer " + tenantAToken);
        crossTenantReq.addHeader("X-Tenant-Id", TENANT_B);

        ResponseEntity<Map<String, Object>> crossResp = controller.listJobs(crossTenantReq, 20);
        assertEquals(403, crossResp.getStatusCode().value());
        assertEquals(
                PlatformAuthGuard.CODE_TENANT_HEADER_MISMATCH, crossResp.getBody().get("code"));

        // VIEWER role attempting write -> 403
        MockHttpServletRequest viewerWriteReq =
                authedRequest("POST", TENANT_A, "viewer-1", Set.of("VIEWER"));
        CreateOcrJobRequest payload =
                new CreateOcrJobRequest(
                        "notes.txt", "text/plain", 128L, "eng", null, "Read-only test", null);
        ResponseEntity<Map<String, Object>> viewerResp =
                controller.createJob(viewerWriteReq, "idem-viewer", payload);
        assertEquals(403, viewerResp.getStatusCode().value());
        assertEquals(PlatformAuthGuard.CODE_FORBIDDEN_ROLE, viewerResp.getBody().get("code"));
    }

    @Test
    void rejectsDisallowedMimePathTraversalAndOversizeWith400() {
        MockHttpServletRequest req = authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));

        // Disallowed MIME type
        ResponseEntity<Map<String, Object>> badMime =
                controller.createJob(
                        req,
                        "idem-bad-mime",
                        new CreateOcrJobRequest(
                                "archive.zip", "application/zip", 512L, "eng", null, "x", null));
        assertEquals(400, badMime.getStatusCode().value());
        assertEquals("UNSUPPORTED_MIME_TYPE", badMime.getBody().get("code"));

        // Path traversal filenames
        for (String badName : List.of("../../etc/passwd", "folder/doc.pdf", "win\\doc.pdf")) {
            ResponseEntity<Map<String, Object>> badPath =
                    controller.createJob(
                            req,
                            "idem-bad-path-" + badName.hashCode(),
                            new CreateOcrJobRequest(
                                    badName, "application/pdf", 512L, "eng", null, "x", null));
            assertEquals(400, badPath.getStatusCode().value());
            assertEquals("INVALID_FILENAME", badPath.getBody().get("code"));
        }

        // Oversized attachment (> 25 MB = 26_214_400 bytes)
        ResponseEntity<Map<String, Object>> tooBig =
                controller.createJob(
                        req,
                        "idem-too-big",
                        new CreateOcrJobRequest(
                                "huge.pdf",
                                "application/pdf",
                                R30OcrService.MAX_ATTACHMENT_BYTES + 1L,
                                "eng",
                                null,
                                "x",
                                null));
        assertEquals(400, tooBig.getStatusCode().value());
        assertEquals("ATTACHMENT_TOO_LARGE", tooBig.getBody().get("code"));
    }

    @Test
    void computesDeterministicSha256DigestAndSplitsOcrTextIntoIndexedChunks() {
        byte[] rawBytes = "PDF-BINARY-CONTENT-V1".getBytes(StandardCharsets.UTF_8);
        String expectedSha256 = R30OcrService.sha256Hex(rawBytes);
        String longOcrText =
                "Section one describes the neural OCR pipeline for scanned multi-page contracts. "
                        + "Section two details deterministic SHA-256 verification and tenant isolation. "
                        + "Section three confirms chunk indexing with exact character offsets and token estimates.";

        MockHttpServletRequest req = authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));
        CreateOcrJobRequest payload =
                new CreateOcrJobRequest(
                        "contract_2026.pdf",
                        "application/pdf",
                        (long) rawBytes.length,
                        "eng",
                        Base64.getEncoder().encodeToString(rawBytes),
                        longOcrText,
                        90);

        ResponseEntity<Map<String, Object>> resp =
                controller.createJob(req, "idem-chunk-1", payload);
        assertEquals(201, resp.getStatusCode().value());
        assertTrue(resp.getHeaders().getCacheControl().contains("no-store"));

        OcrJobRecord job = (OcrJobRecord) resp.getBody().get("job");
        assertNotNull(job);
        assertEquals(expectedSha256, job.attachmentSha256());
        assertFalse(job.quarantined());
        assertEquals("COMPLETED", job.status());
        assertTrue(job.confidenceScore() > 0.9);
        assertTrue(job.chunks().size() >= 3, "Expected OCR text to be split into multiple chunks");

        for (int i = 0; i < job.chunks().size(); i++) {
            OcrChunkRecord chunk = job.chunks().get(i);
            assertEquals(i, chunk.chunkIndex());
            assertEquals(job.id(), chunk.jobId());
            assertTrue(chunk.tokenEstimate() > 0);
            assertTrue(chunk.charOffsetEnd() > chunk.charOffsetStart());
        }
    }

    @Test
    void quarantinesSuspiciousExecutableExtensionAndPayload() {
        MockHttpServletRequest req = authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));

        // Suspicious executable extension disguised as text/plain
        ResponseEntity<Map<String, Object>> extResp =
                controller.createJob(
                        req,
                        "idem-quarantine-ext",
                        new CreateOcrJobRequest(
                                "dropper.exe", "text/plain", 64L, "eng", null, "benign", null));
        assertEquals(201, extResp.getStatusCode().value());
        OcrJobRecord extJob = (OcrJobRecord) extResp.getBody().get("job");
        assertTrue(extJob.quarantined());
        assertEquals("QUARANTINED", extJob.status());
        assertEquals("", extJob.extractedText());
        assertTrue(extJob.chunks().isEmpty());

        // Suspicious PE executable magic bytes ('MZ...') inside base64 payload
        byte[] peBytes = new byte[] {'M', 'Z', 0x00, 0x03, 0x10, 0x20};
        ResponseEntity<Map<String, Object>> magicResp =
                controller.createJob(
                        req,
                        "idem-quarantine-magic",
                        new CreateOcrJobRequest(
                                "scan.pdf",
                                "application/pdf",
                                (long) peBytes.length,
                                "eng",
                                Base64.getEncoder().encodeToString(peBytes),
                                null,
                                null));
        assertEquals(201, magicResp.getStatusCode().value());
        OcrJobRecord magicJob = (OcrJobRecord) magicResp.getBody().get("job");
        assertTrue(magicJob.quarantined());
        assertEquals("QUARANTINED", magicJob.status());
    }

    @Test
    void replaysIdempotentCreateWith200AndRejectsDivergentPayloadWith409() {
        MockHttpServletRequest req = authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));
        CreateOcrJobRequest firstPayload =
                new CreateOcrJobRequest(
                        "receipt.png", "image/png", 2048L, "eng", null, "Total: 42.00 USD", null);

        ResponseEntity<Map<String, Object>> created =
                controller.createJob(req, "idem-replay-42", firstPayload);
        assertEquals(201, created.getStatusCode().value());
        assertEquals(false, created.getBody().get("replayed"));
        OcrJobRecord firstJob = (OcrJobRecord) created.getBody().get("job");

        // Identical payload + same Idempotency-Key -> 200 OK replay
        ResponseEntity<Map<String, Object>> replayed =
                controller.createJob(req, "idem-replay-42", firstPayload);
        assertEquals(200, replayed.getStatusCode().value());
        assertEquals(true, replayed.getBody().get("replayed"));
        assertEquals(firstJob.id(), ((OcrJobRecord) replayed.getBody().get("job")).id());

        // Divergent payload + same Idempotency-Key -> 409 IDEMPOTENCY_CONFLICT
        CreateOcrJobRequest divergentPayload =
                new CreateOcrJobRequest(
                        "receipt.png", "image/png", 2048L, "eng", null, "Total: 99.00 USD", null);
        ResponseEntity<Map<String, Object>> conflict =
                controller.createJob(req, "idem-replay-42", divergentPayload);
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals(R30OcrRepository.CODE_IDEMPOTENCY_CONFLICT, conflict.getBody().get("code"));
    }

    @Test
    void enforcesOptimisticLockingVersionConflict409() {
        MockHttpServletRequest postReq =
                authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));
        OcrJobRecord created =
                (OcrJobRecord)
                        controller
                                .createJob(
                                        postReq,
                                        "idem-optlock",
                                        new CreateOcrJobRequest(
                                                "memo.pdf",
                                                "application/pdf",
                                                512L,
                                                "eng",
                                                null,
                                                "Initial OCR text",
                                                null))
                                .getBody()
                                .get("job");
        assertEquals(1L, created.version());

        MockHttpServletRequest patchReq =
                authedRequest("PATCH", TENANT_A, "op-1", Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> okPatch =
                controller.updateJob(
                        patchReq,
                        created.id(),
                        new UpdateOcrJobRequest(1L, "ARCHIVED", "eng", "Updated OCR text", false));
        assertEquals(200, okPatch.getStatusCode().value());
        OcrJobRecord updated = (OcrJobRecord) okPatch.getBody().get("job");
        assertEquals(2L, updated.version());
        assertEquals("ARCHIVED", updated.status());

        // Stale expectedVersion=1 -> 409 VERSION_CONFLICT
        ResponseEntity<Map<String, Object>> stalePatch =
                controller.updateJob(
                        patchReq,
                        created.id(),
                        new UpdateOcrJobRequest(1L, "COMPLETED", "eng", "Stale write", false));
        assertEquals(409, stalePatch.getStatusCode().value());
        assertEquals(R30OcrRepository.CODE_VERSION_CONFLICT, stalePatch.getBody().get("code"));
    }

    @Test
    void cascadesChunkDeleteWhilePreservingImmutableUsageLedger() {
        MockHttpServletRequest postReq =
                authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));
        OcrJobRecord created =
                (OcrJobRecord)
                        controller
                                .createJob(
                                        postReq,
                                        "idem-cascade",
                                        new CreateOcrJobRequest(
                                                "ledger.pdf",
                                                "application/pdf",
                                                4096L,
                                                "eng",
                                                null,
                                                "First paragraph for chunking. Second paragraph for cascading delete verification.",
                                                40))
                                .getBody()
                                .get("job");
        assertFalse(service.findChunks(TENANT_A, created.id()).isEmpty());

        // Cross-tenant isolation check: tenant B cannot read or delete tenant A's job
        MockHttpServletRequest tenantBGet =
                authedRequest("GET", TENANT_B, "op-b", Set.of("OPERATOR"));
        assertEquals(404, controller.getJob(tenantBGet, created.id()).getStatusCode().value());

        // Tenant A deletes job -> chunks cascade-deleted, usage ledger preserved
        MockHttpServletRequest deleteReq =
                authedRequest("DELETE", TENANT_A, "op-1", Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> deleteResp =
                controller.deleteJob(deleteReq, created.id());
        assertEquals(200, deleteResp.getStatusCode().value());
        assertEquals(true, deleteResp.getBody().get("deleted"));

        assertTrue(service.findChunks(TENANT_A, created.id()).isEmpty());
        MockHttpServletRequest getReq =
                authedRequest("GET", TENANT_A, "viewer-1", Set.of("VIEWER"));
        assertEquals(404, controller.getJob(getReq, created.id()).getStatusCode().value());

        ResponseEntity<Map<String, Object>> usageResp = controller.getUsage(getReq, 100);
        assertEquals(200, usageResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<UsageLedgerRecord> entries =
                (List<UsageLedgerRecord>) usageResp.getBody().get("entries");
        assertTrue(
                entries.stream()
                        .anyMatch(
                                e ->
                                        e.jobId().equals(created.id())
                                                && "CREATE".equals(e.action())));
        assertTrue(
                entries.stream()
                        .anyMatch(
                                e ->
                                        e.jobId().equals(created.id())
                                                && "DELETE".equals(e.action())));
    }

    @Test
    void enforcesPerTenantRateLimit429AndStreamsCloudEventsOverSseEmitter() {
        // Strict bucket capacity = 2 with 0 refill for deterministic 429 verification
        R30OcrService limitedService =
                new R30OcrService(
                        new R30OcrRepository(),
                        objectMapper,
                        Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC),
                        2.0,
                        0.0);
        R30OcrController limitedController = new R30OcrController(authGuard, limitedService);

        MockHttpServletRequest streamReq =
                authedRequest("GET", TENANT_A, "op-1", Set.of("OPERATOR"));
        ResponseEntity<?> sseResp = limitedController.streamEvents(streamReq);
        assertEquals(200, sseResp.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, sseResp.getHeaders().getContentType());
        assertTrue(sseResp.getHeaders().getCacheControl().contains("no-store"));
        assertTrue(sseResp.getBody() instanceof SseEmitter);

        // 2nd request for TENANT_A consumes final token and publishes CloudEvent 1.0
        MockHttpServletRequest postReqA =
                authedRequest("POST", TENANT_A, "op-1", Set.of("OPERATOR"));
        ResponseEntity<Map<String, Object>> createResp =
                limitedController.createJob(
                        postReqA,
                        "idem-rl-1",
                        new CreateOcrJobRequest(
                                "page1.tiff", "image/tiff", 1024L, "eng", null, "OCR ok", null));
        assertEquals(201, createResp.getStatusCode().value());

        List<CloudEventEnvelope> events = limitedService.getRecentEventsForTenant(TENANT_A);
        assertFalse(events.isEmpty());
        CloudEventEnvelope last = events.get(events.size() - 1);
        assertEquals("1.0", last.specversion());
        assertEquals(R30OcrService.CLOUD_EVENT_TYPE, last.type());

        // 3rd request for TENANT_A hits 429 RATE_LIMIT_EXCEEDED
        ResponseEntity<Map<String, Object>> throttled =
                limitedController.listJobs(
                        authedRequest("GET", TENANT_A, "op-1", Set.of("OPERATOR")), 10);
        assertEquals(429, throttled.getStatusCode().value());
        assertEquals("RATE_LIMIT_EXCEEDED", throttled.getBody().get("code"));
        assertEquals(true, throttled.getBody().get("retryable"));

        // TENANT_B has its own isolated token bucket and still succeeds
        ResponseEntity<Map<String, Object>> tenantBOk =
                limitedController.listJobs(
                        authedRequest("GET", TENANT_B, "op-b", Set.of("OPERATOR")), 10);
        assertEquals(200, tenantBOk.getStatusCode().value());
    }
}
