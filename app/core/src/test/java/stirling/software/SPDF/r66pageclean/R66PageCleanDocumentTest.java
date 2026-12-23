package stirling.software.SPDF.r66pageclean;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

class R66PageCleanDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R66PageCleanController.class,
        R66PageCleanService.class,
        R66PageCleanRepository.class,
        R66PageCleanTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        var zip =
                unzip(
                        verify(
                                beans,
                                Map.of(
                                        "profileName",
                                        "Invoices",
                                        "blankThresholdPct",
                                        99,
                                        "maxSkewDegrees",
                                        5,
                                        "dedupMode",
                                        "PERCEPTUAL_PHASH",
                                        "dropBlankPages",
                                        true),
                                List.of(sample("Invoice 1", "", "Invoice 1", "Invoice 2")),
                                ""));
        var csv = new String(zip.get("pages.csv"), StandardCharsets.UTF_8);
        assertTrue(csv.contains("2,,BLANK"));
        assertTrue(csv.contains("3,,DUPLICATE"));
        assertTrue(csv.contains("4,2,KEPT"));
        try (var doc = open(zip.get("cleaned.pdf"))) {
            assertEquals(2, doc.getNumberOfPages());
            assertTrue(new PDFTextStripper().getText(doc).contains("Invoice 2"));
        }
    }

    @Test
    void deskewsRepeatedLinesAndRetainsFaintMarks() throws Exception {
        var tool = new R66PageCleanTool();
        var config =
                new Settings(
                        Map.of(
                                "dedup_mode",
                                "DISABLED",
                                "blank_threshold_pct",
                                95,
                                "max_skew_degrees",
                                7,
                                "drop_blank_pages",
                                true),
                        "actor",
                        "now");
        byte[] scan;
        try (var d = open(sample("", ""))) {
            try (var out = overlay(d, d.getPage(0))) {
                for (int y = 30; y < 320; y += 20) {
                    out.moveTo(22, y);
                    out.lineTo(256, y + 12);
                    out.stroke();
                }
            }
            try (var out = overlay(d, d.getPage(1))) {
                out.setNonStrokingColor(0.94f);
                out.addRect(90, 110, 20, 20);
                out.fill();
            }
            scan = save(d);
        }
        var csv =
                new String(
                        unzip(tool.produce(config, List.of(scan), "").bytes()).get("pages.csv"),
                        StandardCharsets.UTF_8);
        assertTrue(csv.contains("2,2,KEPT"));
        assertEquals(-3, Double.parseDouble(csv.lines().toList().get(1).split(",")[3]), 0.5);
        assertThrows(InvalidDocument.class, () -> tool.produce(config, List.of(sample("")), ""));
    }
}
