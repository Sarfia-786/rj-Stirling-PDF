package stirling.software.SPDF.r77stampqr;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

class R77StampQrDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R77StampQrController.class,
        R77StampQrService.class,
        R77StampQrRepository.class,
        R77StampQrTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        byte[] source;
        try (var d = open(sample("Certificate"))) {
            d.getPage(0).setCropBox(new PDRectangle(10, 10, 270, 330));
            d.getPage(0).setRotation(90);
            source = save(d);
        }
        var bytes =
                verify(
                        beans,
                        Map.of(
                                "assetName",
                                "Verified",
                                "assetType",
                                "QR_CODE",
                                "payloadTemplate",
                                "Verified {user}",
                                "opacityPercent",
                                100,
                                "includeTimestamp",
                                false,
                                "status",
                                "APPROVED"),
                        List.of(source),
                        "");
        try (var doc = open(bytes)) {
            var page = render(doc, 0, 144);
            int w = page.getWidth(), h = page.getHeight();
            var luminance = new RGBLuminanceSource(w, h, page.getRGB(0, 0, w, h, null, 0, w));
            assertEquals(
                    "Verified editor",
                    new MultiFormatReader()
                            .decode(new BinaryBitmap(new HybridBinarizer(luminance)))
                            .getText());
        }
        assertThrows(
                InvalidDocument.class,
                () ->
                        new R77StampQrTool()
                                .produce(
                                        new Settings(Map.of("status", "REVOKED"), "editor", "date"),
                                        List.of(source),
                                        ""));
    }

    @Test
    void expandsApprovalTokensAtTheReceiptTime() throws Exception {
        var tool = new R77StampQrTool();
        var config =
                new Settings(
                        Map.of(
                                "asset_name",
                                "Approved",
                                "asset_type",
                                "CORPORATE_SEAL",
                                "payload_template",
                                "{date} {user}",
                                "include_timestamp",
                                false,
                                "opacity_percent",
                                85,
                                "status",
                                "APPROVED"),
                        "editor",
                        "2026-12-23T00:00:00Z");
        try (var out = open(tool.produce(config, List.of(sample("First", "Second")), "").bytes())) {
            assertEquals(
                    2,
                    new org.apache.pdfbox.text.PDFTextStripper()
                            .getText(out)
                            .lines()
                            .filter(line -> line.contains("2026-12-23 editor"))
                            .count());
        }
    }

    @Test
    void bindsImageToApprovedAssetVersion() throws Exception {
        var image =
                new java.awt.image.BufferedImage(
                        192, 192, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var output = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "PNG", output);
        String data = java.util.Base64.getEncoder().encodeToString(output.toByteArray());
        var config =
                new Settings(
                        Map.of(
                                "asset_type",
                                "RUBBER_STAMP",
                                "status",
                                "APPROVED",
                                "asset_name",
                                "OK",
                                "payload_template",
                                "[png:" + sha(data) + "]Review",
                                "opacity_percent",
                                100,
                                "include_timestamp",
                                false),
                        "editor",
                        "2026-12-23T00:00:00Z");
        var tool = new R77StampQrTool();
        var docs = List.of(sample("First"));
        assertThrows(InvalidDocument.class, () -> tool.produce(config, docs, "wrong"));
        try (var d = open(tool.produce(config, docs, data).bytes())) {
            assertTrue(d.getPage(0).getResources().getXObjectNames().iterator().hasNext());
            assertTrue(new org.apache.pdfbox.text.PDFTextStripper().getText(d).contains("Review"));
        }
    }

    @Test
    void keepsNativeQrModulesReadableForLongerUnicodePayload() throws Exception {
        String payload = "Résumé • approved for review / ".repeat(5);
        var settings =
                new Settings(
                        Map.of(
                                "status",
                                "APPROVED",
                                "asset_type",
                                "QR_CODE",
                                "payload_template",
                                payload,
                                "include_timestamp",
                                false,
                                "opacity_percent",
                                100),
                        "editor",
                        "2026-12-23T00:00:00Z");
        var bytes = new R77StampQrTool().produce(settings, List.of(sample("Invoice")), "").bytes();
        try (var doc = open(bytes)) {
            var res = doc.getPage(0).getResources();
            var image =
                    (org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject)
                            res.getXObject(res.getXObjectNames().iterator().next());
            assertFalse(image.getInterpolate());
            assertTrue(image.getWidth() < 200);
            var page = render(doc, 0, 216);
            int w = page.getWidth(), h = page.getHeight();
            var luminance = new RGBLuminanceSource(w, h, page.getRGB(0, 0, w, h, null, 0, w));
            assertEquals(
                    payload,
                    new MultiFormatReader()
                            .decode(new BinaryBitmap(new HybridBinarizer(luminance)))
                            .getText());
        }
    }
}
