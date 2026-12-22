package stirling.software.SPDF.r34ocr;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactRequest;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactionRecord;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrTenantUsage;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.SealRedactionRequest;

import tools.jackson.databind.ObjectMapper;

class R34OcrRedactionProductionTest {

    private PlatformTokenCodec tokenCodec;
    private PlatformAuthGuard authGuard;
    private R34OcrRedactionService service;
    private R34OcrRedactionController controller;
    private String piiPdfBase64;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        byte[] key = "r43-f02-test-signing-key-32bytes!".getBytes(StandardCharsets.UTF_8);
        tokenCodec = new PlatformTokenCodec(key, mapper, Clock.systemUTC());
        authGuard = new PlatformAuthGuard(tokenCodec);
        R34OcrRedactionRepository repo =
                new R34OcrRedactionRepository((javax.sql.DataSource) null, mapper);
        service = new R34OcrRedactionService(repo, mapper, key);
        controller = new R34OcrRedactionController(service, authGuard);

        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                cs.newLineAtOffset(50, 700);
                cs.showText("Applicant SSN 123-45-6789 email alice@example.com phone 555-234-5678");
                cs.endText();
            }
            doc.save(baos);
            piiPdfBase64 = Base64.getEncoder().encodeToString(baos.toByteArray());
        }
    }

    @Test
    void imageOnlyAndMixedPdfFailClosedWithoutRecordingACompletedRequest() throws Exception {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        MockHttpServletRequest req = authReq(token);
        for (boolean withTextPage : new boolean[] {false, true}) {
            String idempotencyKey = "scan-" + withTextPage;
            var image = new BufferedImage(560, 120, BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
                graphics.setColor(Color.BLACK);
                graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 28));
                graphics.drawString("Scan: sample@example.test", 12, 70);
            } finally {
                graphics.dispose();
            }
            String scan;
            try (var document =
                            withTextPage
                                    ? Loader.loadPDF(Base64.getDecoder().decode(piiPdfBase64))
                                    : new PDDocument();
                    var bytes = new ByteArrayOutputStream()) {
                var scanPage = new PDPage();
                document.addPage(scanPage);
                try (var content = new PDPageContentStream(document, scanPage)) {
                    content.drawImage(LosslessFactory.createFromImage(document, image), 24, 600);
                }
                document.save(bytes);
                scan = Base64.getEncoder().encodeToString(bytes.toByteArray());
            }
            var rejected =
                    controller.submitRedaction(
                            req,
                            idempotencyKey,
                            new OcrRedactRequest(scan, null, List.of("EMAIL"), true, 16));
            assertEquals(400, rejected.getStatusCode().value());
            var corrected =
                    controller.submitRedaction(
                            req,
                            idempotencyKey,
                            new OcrRedactRequest(piiPdfBase64, null, List.of("EMAIL"), true, 16));
            assertEquals(200, corrected.getStatusCode().value());
            assertEquals(
                    1,
                    assertInstanceOf(OcrRedactionRecord.class, corrected.getBody())
                            .piiEntitiesRedacted());
        }
    }

    @Test
    void permanentlyScrubsPiiFromPdfStreamWithDeterministicCacheAuditChainAndCascadeDelete()
            throws Exception {
        String token =
                tokenCodec.issueBearerToken(
                        "tenant-a", "op-a", Set.of("OPERATOR"), Duration.ofHours(1));
        MockHttpServletRequest req = authReq(token);

        OcrRedactRequest payload =
                new OcrRedactRequest(
                        piiPdfBase64, null, List.of("SSN", "EMAIL", "PHONE"), true, 16);
        ResponseEntity<?> first = controller.submitRedaction(req, "idem-f02-1", payload);
        assertEquals(200, first.getStatusCode().value());
        OcrRedactionRecord rec = assertInstanceOf(OcrRedactionRecord.class, first.getBody());
        assertEquals(3, rec.piiEntitiesRedacted());
        assertFalse(rec.redactedTextPreview().contains("123-45-6789"));
        assertFalse(rec.redactedTextPreview().contains("alice@example.com"));
        assertTrue(rec.redactedTextPreview().contains("[REDACTED:SSN]"));
        assertTrue(
                service.verifyOutputHmac("tenant-a", rec.redactedTextSha256(), rec.outputHmac()));

        ResponseEntity<?> artifactResp = controller.getScrubbedArtifact(req, rec.id());
        assertEquals(200, artifactResp.getStatusCode().value());
        byte[] scrubbedBytes = assertInstanceOf(byte[].class, artifactResp.getBody());
        try (PDDocument scrubbed = Loader.loadPDF(scrubbedBytes)) {
            String extracted = new PDFTextStripper().getText(scrubbed);
            assertFalse(extracted.contains("123-45-6789"));
            assertTrue(extracted.contains("[REDACTED:SSN]"));
        }

        ResponseEntity<?> replay = controller.submitRedaction(req, "idem-f02-1", payload);
        assertEquals(rec.id(), ((OcrRedactionRecord) replay.getBody()).id());

        ResponseEntity<?> divergent =
                controller.submitRedaction(
                        req,
                        "idem-f02-1",
                        new OcrRedactRequest(null, "different text", List.of("SSN"), false, 8));
        assertEquals(409, divergent.getStatusCode().value());

        ResponseEntity<?> cachedRun = controller.submitRedaction(req, "idem-f02-2", payload);
        OcrRedactionRecord cachedRec =
                assertInstanceOf(OcrRedactionRecord.class, cachedRun.getBody());
        assertTrue(cachedRec.cacheHit());

        ResponseEntity<?> sealed =
                controller.sealRedaction(
                        req, rec.id(), new SealRedactionRequest(1L, "VERIFIED_REDACTED", "ok"));
        assertEquals(200, sealed.getStatusCode().value());
        assertEquals(2L, ((OcrRedactionRecord) sealed.getBody()).version());

        ResponseEntity<?> stale =
                controller.sealRedaction(
                        req, rec.id(), new SealRedactionRequest(1L, "ARCHIVED", "stale"));
        assertEquals(409, stale.getStatusCode().value());

        ResponseEntity<?> streamResp = controller.streamRedaction(req, rec.id());
        assertEquals(200, streamResp.getStatusCode().value());

        OcrTenantUsage usage =
                assertInstanceOf(OcrTenantUsage.class, controller.getUsage(req).getBody());
        assertEquals(2L, usage.totalJobs());
        assertEquals(1L, usage.cacheHits());

        assertEquals(204, controller.deleteRedaction(req, rec.id()).getStatusCode().value());
        assertEquals(404, controller.getRedaction(req, rec.id()).getStatusCode().value());
    }

    @Test
    void enforcesFailClosedAuthBackpressureLimitsCrossTenantAndPerTenantDegradedIsolation() {
        MockHttpServletRequest unauth = new MockHttpServletRequest();
        assertEquals(401, controller.getUsage(unauth).getStatusCode().value());

        String viewerA =
                tokenCodec.issueBearerToken(
                        "tenant-a", "viewer-a", Set.of("VIEWER"), Duration.ofHours(1));
        assertEquals(
                403,
                controller
                        .submitRedaction(
                                authReq(viewerA),
                                "idem-v",
                                new OcrRedactRequest(null, "hello", List.of("SSN"), false, 8))
                        .getStatusCode()
                        .value());

        String adminA =
                tokenCodec.issueBearerToken(
                        "tenant-a", "admin-a", Set.of("ADMIN"), Duration.ofHours(1));
        String opB =
                tokenCodec.issueBearerToken(
                        "tenant-b", "op-b", Set.of("OPERATOR"), Duration.ofHours(1));

        assertEquals(
                400,
                controller
                        .submitRedaction(
                                authReq(adminA),
                                "idem-bp",
                                new OcrRedactRequest(null, "hi", List.of("SSN"), false, 999))
                        .getStatusCode()
                        .value());

        assertEquals(
                200, controller.toggleDegradedMode(authReq(adminA), true).getStatusCode().value());
        OcrRedactionRecord recA =
                (OcrRedactionRecord)
                        controller
                                .submitRedaction(
                                        authReq(adminA),
                                        "idem-deg-a",
                                        new OcrRedactRequest(
                                                piiPdfBase64, null, List.of("SSN"), true, 16))
                                .getBody();
        OcrRedactionRecord recB =
                (OcrRedactionRecord)
                        controller
                                .submitRedaction(
                                        authReq(opB),
                                        "idem-deg-b",
                                        new OcrRedactRequest(
                                                piiPdfBase64, null, List.of("SSN"), true, 16))
                                .getBody();
        assertTrue(recA.degradedFallbackUsed());
        assertFalse(recB.degradedFallbackUsed());
        assertEquals(404, controller.getRedaction(authReq(opB), recA.id()).getStatusCode().value());
    }

    private static MockHttpServletRequest authReq(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        return req;
    }
}
