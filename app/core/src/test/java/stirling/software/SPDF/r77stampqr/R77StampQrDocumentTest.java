package stirling.software.SPDF.r77stampqr;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.*;
import java.util.*;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.*;
import org.apache.pdfbox.pdmodel.interactive.annotation.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import org.junit.jupiter.api.Test;

import com.google.zxing.*;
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
}
