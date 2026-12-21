package stirling.software.SPDF.pdfa3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.AcknowledgeRequest;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ComplianceFinding;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.DegradedModeRequest;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.TenantUsageSnapshot;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidatePdfA3Request;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationAuditEntry;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationRecord;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.WebhookConfig;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.service.VeraPDFService;

import tools.jackson.databind.ObjectMapper;

class PdfA3ValidatorProductionTest {

    private static final String TEST_SECRET =
            "stirling-r43-f04-production-hmac-signing-key-32bytes-minimum";

    private ObjectMapper objectMapper;
    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private PdfA3ValidatorRepository repository;
    private PdfA3ValidatorService service;
    private PdfA3ValidatorController controller;

    private String tenantAOperatorToken;
    private String tenantAAdminToken;
    private String tenantAViewerToken;
    private String tenantBOperatorToken;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        tokenCodec =
                new PlatformTokenCodec(
                        TEST_SECRET.getBytes(StandardCharsets.UTF_8),
                        objectMapper,
                        Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        repository = new PdfA3ValidatorRepository(objectMapper);
        var veraPdf = new VeraPDFService();
        veraPdf.initialize();
        service = new PdfA3ValidatorService(repository, objectMapper, Clock.systemUTC(), veraPdf);
        controller = new PdfA3ValidatorController(service, authGuard);

        tenantAOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        tenantAAdminToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        tenantAViewerToken =
                tokenCodec.issueBearerToken(
                        "tenant-a", "user-viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
        tenantBOperatorToken =
                tokenCodec.issueBearerToken(
                        "tenant-b", "user-op-b", Set.of("OPERATOR"), Duration.ofHours(1));
    }

    @Test
    void validateRealPdfBoxDocumentAndVerifyGroundedFindingsAuditChainAndWebhookHmac()
            throws IOException {
        byte[] pdfBytes = createRealPdf("Archival Invoice #4304", false);
        String pdfBase64 = Base64.getEncoder().encodeToString(pdfBytes);
        String webhookSecret = "whsec_live_9876543210abcdef";

        ValidatePdfA3Request requestBody =
                new ValidatePdfA3Request(
                        "idem-001",
                        "PDF/A-3B",
                        pdfBase64,
                        "invoice.pdf",
                        new WebhookConfig("https://hooks.example.com/pdfa3", webhookSecret));

        ResponseEntity<?> createResp =
                controller.createValidation(requestBody, bearerRequest(tenantAOperatorToken));
        assertEquals(201, createResp.getStatusCode().value());

        ValidationRecord created = assertInstanceOf(ValidationRecord.class, createResp.getBody());
        assertEquals("tenant-a", created.tenantId());
        assertEquals("PDF/A-3B", created.conformanceLevel());
        assertEquals(PdfA3ValidatorService.EVENT_TYPE, created.eventType());
        assertEquals(1L, created.version());
        assertFalse(created.degradedFallbackUsed());
        assertTrue(created.confidenceScore() >= 0.0 && created.confidenceScore() <= 1.0);
        assertTrue(created.latencyMs() >= 0L);
        assertFalse(created.compliant());
        assertFalse(created.findings().isEmpty());
        for (ComplianceFinding finding : created.findings()) {
            assertNotNull(finding.sourceSpan());
            assertFalse(finding.sourceSpan().isBlank());
        }

        String canonicalPayload =
                service.buildCanonicalWebhookPayload(
                        created.id(),
                        created.tenantId(),
                        created.payloadSha256(),
                        created.conformanceLevel(),
                        created.compliant(),
                        created.confidenceScore(),
                        created.auditChecksum());
        assertNotNull(created.webhookSignature());
        assertTrue(
                PdfA3ValidatorService.verifyWebhookSignature(
                        webhookSecret, canonicalPayload, created.webhookSignature()));
        assertFalse(
                PdfA3ValidatorService.verifyWebhookSignature(
                        webhookSecret, canonicalPayload + "tampered", created.webhookSignature()));

        ResponseEntity<?> replayResp =
                controller.createValidation(requestBody, bearerRequest(tenantAOperatorToken));
        assertEquals(201, replayResp.getStatusCode().value());
        ValidationRecord replayed = assertInstanceOf(ValidationRecord.class, replayResp.getBody());
        assertEquals(created.id(), replayed.id());

        ResponseEntity<?> ackResp =
                controller.acknowledgeValidation(
                        created.id(),
                        new AcknowledgeRequest(1L, "Reviewed archival gaps"),
                        bearerRequest(tenantAOperatorToken));
        assertEquals(200, ackResp.getStatusCode().value());
        ValidationRecord acknowledged = assertInstanceOf(ValidationRecord.class, ackResp.getBody());
        assertEquals(2L, acknowledged.version());
        assertEquals(PdfA3ValidatorService.STATE_ACKNOWLEDGED, acknowledged.state());

        ResponseEntity<?> getResp =
                controller.getValidation(created.id(), bearerRequest(tenantAViewerToken));
        assertEquals(200, getResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> getBody = assertInstanceOf(Map.class, getResp.getBody());
        assertEquals(Boolean.TRUE, getBody.get("auditChainValid"));
        @SuppressWarnings("unchecked")
        List<ValidationAuditEntry> auditTrail =
                assertInstanceOf(List.class, getBody.get("auditTrail"));
        assertEquals(2, auditTrail.size());
        assertEquals(PdfA3ValidatorService.GENESIS_CHECKSUM, auditTrail.get(0).previousChecksum());
        assertEquals(auditTrail.get(0).entryChecksum(), auditTrail.get(1).previousChecksum());

        ResponseEntity<?> streamResp =
                controller.streamValidation(created.id(), bearerRequest(tenantAViewerToken));
        assertEquals(200, streamResp.getStatusCode().value());
        assertEquals(MediaType.TEXT_EVENT_STREAM, streamResp.getHeaders().getContentType());
        assertInstanceOf(SseEmitter.class, streamResp.getBody());

        ResponseEntity<?> deleteResp =
                controller.deleteValidation(created.id(), bearerRequest(tenantAOperatorToken));
        assertEquals(200, deleteResp.getStatusCode().value());

        ResponseEntity<?> afterDeleteGet =
                controller.getValidation(created.id(), bearerRequest(tenantAViewerToken));
        assertEquals(404, afterDeleteGet.getStatusCode().value());
        assertTrue(repository.findAuditEntries(created.id(), "tenant-a").isEmpty());

        ResponseEntity<?> usageResp = controller.getUsage(bearerRequest(tenantAViewerToken));
        assertEquals(200, usageResp.getStatusCode().value());
        TenantUsageSnapshot usage =
                assertInstanceOf(TenantUsageSnapshot.class, usageResp.getBody());
        assertEquals(1L, usage.totalValidations());
        assertEquals(1L, usage.nonCompliantCount());
        assertEquals(1L, usage.acknowledgedCount());
        assertEquals(1L, usage.deletedCount());
        assertEquals(pdfBytes.length, usage.totalBytesProcessed());
    }

    @Test
    void rejectMissingInvalidAndForgedHeaderAuthWith401() throws IOException {
        String pdfBase64 = Base64.getEncoder().encodeToString(createRealPdf("Auth Test", false));
        ValidatePdfA3Request req =
                new ValidatePdfA3Request("idem-auth", "PDF/A-3B", pdfBase64, "a.pdf", null);

        MockHttpServletRequest forgedHeaderRequest = new MockHttpServletRequest();
        forgedHeaderRequest.addHeader("X-Actor-Id", "spoofed-admin");
        forgedHeaderRequest.addHeader("X-User-Id", "spoofed-admin");
        forgedHeaderRequest.addHeader("X-Roles", "ADMIN,OWNER");
        forgedHeaderRequest.addHeader("X-Tenant-Id", "tenant-a");

        ResponseEntity<?> missingResp = controller.createValidation(req, forgedHeaderRequest);
        assertEquals(401, missingResp.getStatusCode().value());

        MockHttpServletRequest invalidTokenReq = new MockHttpServletRequest();
        invalidTokenReq.addHeader("Authorization", "Bearer stirling_v2.invalid.signature");
        ResponseEntity<?> invalidResp = controller.createValidation(req, invalidTokenReq);
        assertEquals(401, invalidResp.getStatusCode().value());
    }

    @Test
    void enforce403OnCrossTenantAccessTenantHeaderMismatchAndViewerWrite() throws IOException {
        String pdfBase64 = Base64.getEncoder().encodeToString(createRealPdf("Tenant Test", false));
        ValidatePdfA3Request req =
                new ValidatePdfA3Request("idem-rbac", "PDF/A-3B", pdfBase64, "rbac.pdf", null);

        ResponseEntity<?> viewerWriteResp =
                controller.createValidation(req, bearerRequest(tenantAViewerToken));
        assertEquals(403, viewerWriteResp.getStatusCode().value());

        MockHttpServletRequest mismatchedTenantHeader = bearerRequest(tenantAOperatorToken);
        mismatchedTenantHeader.addHeader("X-Tenant-Id", "tenant-b");
        ResponseEntity<?> mismatchResp = controller.createValidation(req, mismatchedTenantHeader);
        assertEquals(403, mismatchResp.getStatusCode().value());

        ResponseEntity<?> createdResp =
                controller.createValidation(req, bearerRequest(tenantAOperatorToken));
        assertEquals(201, createdResp.getStatusCode().value());
        ValidationRecord created = assertInstanceOf(ValidationRecord.class, createdResp.getBody());

        ResponseEntity<?> crossTenantGet =
                controller.getValidation(created.id(), bearerRequest(tenantBOperatorToken));
        assertEquals(403, crossTenantGet.getStatusCode().value());

        ResponseEntity<?> crossTenantAck =
                controller.acknowledgeValidation(
                        created.id(),
                        new AcknowledgeRequest(1L, "cross-tenant attempt"),
                        bearerRequest(tenantBOperatorToken));
        assertEquals(403, crossTenantAck.getStatusCode().value());

        ResponseEntity<?> crossTenantDelete =
                controller.deleteValidation(created.id(), bearerRequest(tenantBOperatorToken));
        assertEquals(403, crossTenantDelete.getStatusCode().value());

        ResponseEntity<?> nonAdminDegraded =
                controller.setDegradedMode(
                        new DegradedModeRequest(true), bearerRequest(tenantAOperatorToken));
        assertEquals(403, nonAdminDegraded.getStatusCode().value());
    }

    @Test
    void rejectSsrfWebhooksAndCorruptOrEmptyPayloadsWith400() throws IOException {
        String pdfBase64 = Base64.getEncoder().encodeToString(createRealPdf("SSRF Test", false));
        List<String> blockedUrls =
                List.of(
                        "http://169.254.169.254/latest/meta-data",
                        "https://169.254.169.254/latest/meta-data",
                        "http://127.0.0.1/callback",
                        "https://127.0.0.1/callback",
                        "https://localhost/callback",
                        "https://10.0.0.5/internal",
                        "https://172.16.10.1/internal",
                        "https://192.168.1.50/internal",
                        "http://hooks.example.com/non-https");

        int idx = 0;
        for (String url : blockedUrls) {
            ValidatePdfA3Request ssrfReq =
                    new ValidatePdfA3Request(
                            "idem-ssrf-" + idx++,
                            "PDF/A-3B",
                            pdfBase64,
                            "ssrf.pdf",
                            new WebhookConfig(url, "whsec_valid_secret_123456"));
            ResponseEntity<?> resp =
                    controller.createValidation(ssrfReq, bearerRequest(tenantAOperatorToken));
            assertEquals(400, resp.getStatusCode().value(), "Expected 400 for URL: " + url);
        }

        ValidatePdfA3Request emptyReq =
                new ValidatePdfA3Request("idem-empty", "PDF/A-3B", "", "empty.pdf", null);
        assertEquals(
                400,
                controller
                        .createValidation(emptyReq, bearerRequest(tenantAOperatorToken))
                        .getStatusCode()
                        .value());

        String corruptBase64 =
                Base64.getEncoder()
                        .encodeToString("NOT_A_PDF_PAYLOAD".getBytes(StandardCharsets.UTF_8));
        ValidatePdfA3Request corruptReq =
                new ValidatePdfA3Request(
                        "idem-corrupt", "PDF/A-3B", corruptBase64, "corrupt.pdf", null);
        assertEquals(
                400,
                controller
                        .createValidation(corruptReq, bearerRequest(tenantAOperatorToken))
                        .getStatusCode()
                        .value());
    }

    @Test
    void enforce409OnDivergentIdempotencyPayloadAndStaleExpectedVersion() throws IOException {
        String pdfA = Base64.getEncoder().encodeToString(createRealPdf("Payload One", false));
        String pdfB = Base64.getEncoder().encodeToString(createRealPdf("Payload Two", false));

        ResponseEntity<?> first =
                controller.createValidation(
                        new ValidatePdfA3Request("idem-conflict", "PDF/A-3B", pdfA, "1.pdf", null),
                        bearerRequest(tenantAOperatorToken));
        assertEquals(201, first.getStatusCode().value());
        ValidationRecord created = assertInstanceOf(ValidationRecord.class, first.getBody());

        ResponseEntity<?> divergent =
                controller.createValidation(
                        new ValidatePdfA3Request("idem-conflict", "PDF/A-3B", pdfB, "2.pdf", null),
                        bearerRequest(tenantAOperatorToken));
        assertEquals(409, divergent.getStatusCode().value());

        ResponseEntity<?> staleAck =
                controller.acknowledgeValidation(
                        created.id(),
                        new AcknowledgeRequest(99L, "stale version"),
                        bearerRequest(tenantAOperatorToken));
        assertEquals(409, staleAck.getStatusCode().value());
    }

    @Test
    void isolateDegradedModePerTenantWithFastDeterministicFallback() throws IOException {
        ResponseEntity<?> toggleResp =
                controller.setDegradedMode(
                        new DegradedModeRequest(true), bearerRequest(tenantAAdminToken));
        assertEquals(200, toggleResp.getStatusCode().value());

        String pdfBase64 =
                Base64.getEncoder().encodeToString(createRealPdf("Degraded Mode Check", true));

        ResponseEntity<?> tenantAResp =
                controller.createValidation(
                        new ValidatePdfA3Request(
                                "idem-deg-a", "PDF/A-3B", pdfBase64, "deg-a.pdf", null),
                        bearerRequest(tenantAOperatorToken));
        assertEquals(201, tenantAResp.getStatusCode().value());
        ValidationRecord recA = assertInstanceOf(ValidationRecord.class, tenantAResp.getBody());
        assertTrue(recA.degradedFallbackUsed());
        assertFalse(recA.compliant());
        assertTrue(recA.latencyMs() < 35L, "Degraded fallback should stay under 35ms");
        assertTrue(
                recA.findings().stream().anyMatch(f -> "PDFA3-DEGRADED-MODE".equals(f.ruleId())));

        ResponseEntity<?> tenantBResp =
                controller.createValidation(
                        new ValidatePdfA3Request(
                                "idem-deg-b", "PDF/A-3B", pdfBase64, "deg-b.pdf", null),
                        bearerRequest(tenantBOperatorToken));
        assertEquals(201, tenantBResp.getStatusCode().value());
        ValidationRecord recB = assertInstanceOf(ValidationRecord.class, tenantBResp.getBody());
        assertFalse(recB.degradedFallbackUsed());
    }

    @Test
    void realValidatorDistinguishesConformantExactProfileAndUnverifiedFallback() throws Exception {
        byte[] fixture;
        try (var file = getClass().getResourceAsStream("/pdfa/valid-pdfa-2b.pdf")) {
            assertNotNull(file);
            fixture = file.readAllBytes();
        }
        byte[] pdfA3;
        try (var pdf = Loader.loadPDF(fixture);
                var bytes = new ByteArrayOutputStream()) {
            var metadata = pdf.getDocumentCatalog().getMetadata();
            String xmp = new String(metadata.toByteArray(), StandardCharsets.UTF_8);
            String pdfa3 =
                    xmp.replace("pdfaid:part>2<", "pdfaid:part>3<")
                            .replace("pdfaid:part=\"2\"", "pdfaid:part=\"3\"")
                            .replace("pdfaid:part='2'", "pdfaid:part='3'");
            assertFalse(pdfa3.equals(xmp), "Fixture must declare PDF/A part 2");
            metadata.importXMPMetadata(pdfa3.getBytes(StandardCharsets.UTF_8));
            pdf.save(bytes, CompressParameters.NO_COMPRESSION);
            pdfA3 = bytes.toByteArray();
        }

        var compliant = validateFixture("valid-3b", "PDF/A-3B", pdfA3);
        assertTrue(compliant.compliant(), () -> compliant.findings().toString());
        assertTrue(
                compliant.findings().stream()
                        .anyMatch(f -> f.ruleId().equals("PDFA3-VERAPDF-PASS")));

        var wrongProfile = validateFixture("wrong-level", "PDF/A-3A", pdfA3);
        assertFalse(wrongProfile.compliant());
        assertTrue(
                wrongProfile.findings().stream()
                        .anyMatch(f -> f.ruleId().equals("PDFA3-VERAPDF-FAIL")));

        service.setDegradedMode("tenant-a", true);
        var fallback = validateFixture("degraded-proof", "PDF/A-3B", pdfA3);
        assertFalse(fallback.compliant());
        assertTrue(
                fallback.findings().stream()
                        .anyMatch(f -> f.ruleId().equals("PDFA3-NOT-VERIFIED")));
    }

    @Test
    void oversizedMetadataProducesNoAuthoritativeVerdict() throws Exception {
        byte[] pdf;
        try (var document = new PDDocument();
                var bytes = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            var metadata = new PDMetadata(document);
            metadata.importXMPMetadata(
                    new byte[stirling.software.common.util.XmpUtils.MAX_XMP_BYTES + 1]);
            document.getDocumentCatalog().setMetadata(metadata);
            document.save(bytes);
            pdf = bytes.toByteArray();
        }
        var result = validateFixture("large-xmp", "PDF/A-3B", pdf);
        assertFalse(result.compliant());
        assertTrue(
                result.findings().stream().anyMatch(f -> f.ruleId().equals("PDFA3-NOT-VERIFIED")));
    }

    private ValidationRecord validateFixture(String idempotencyKey, String profile, byte[] pdf) {
        var response =
                controller.createValidation(
                        new ValidatePdfA3Request(
                                idempotencyKey,
                                profile,
                                Base64.getEncoder().encodeToString(pdf),
                                "fixture.pdf",
                                null),
                        bearerRequest(tenantAOperatorToken));
        assertEquals(201, response.getStatusCode().value());
        return assertInstanceOf(ValidationRecord.class, response.getBody());
    }

    private static MockHttpServletRequest bearerRequest(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }

    private static byte[] createRealPdf(String text, boolean includeXmpPart3) throws IOException {
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(72, 720);
                cs.showText(text);
                cs.endText();
            }
            if (includeXmpPart3) {
                String xmp =
                        """
                        <?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
                        <x:xmpmeta xmlns:x="adobe:ns:meta/">
                          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                            <rdf:Description xmlns:pdfaid="http://www.aiim.org/pdfa/ns/id/">
                              <pdfaid:part>3</pdfaid:part>
                              <pdfaid:conformance>B</pdfaid:conformance>
                            </rdf:Description>
                          </rdf:RDF>
                        </x:xmpmeta>
                        <?xpacket end="w"?>
                        """;
                PDMetadata metadata = new PDMetadata(doc);
                metadata.importXMPMetadata(xmp.getBytes(StandardCharsets.UTF_8));
                doc.getDocumentCatalog().setMetadata(metadata);
            }
            doc.save(baos, CompressParameters.NO_COMPRESSION);
            return baos.toByteArray();
        }
    }
}
