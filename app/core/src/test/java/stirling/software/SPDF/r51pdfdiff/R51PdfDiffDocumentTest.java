package stirling.software.SPDF.r51pdfdiff;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

class R51PdfDiffDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R51PdfDiffController.class,
        R51PdfDiffService.class,
        R51PdfDiffRepository.class,
        R51PdfDiffTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        var a = sample("Same", "One");
        var b = sample("Same", "Two", "New");
        var zip =
                unzip(
                        verify(
                                beans,
                                Map.of(
                                        "baselineDocSha256",
                                        sha(a),
                                        "candidateDocSha256",
                                        sha(b),
                                        "diffMode",
                                        "HYBRID_PIXEL_STRUCTURAL",
                                        "renderDpi",
                                        96,
                                        "tolerancePct",
                                        1),
                                List.of(a, b),
                                ""));
        String csv = new String(zip.get("comparison.csv"), StandardCharsets.UTF_8);
        assertTrue(csv.contains("1,UNCHANGED,0,"));
        assertTrue(csv.contains("2,CHANGED,"));
        assertFalse(csv.contains("2,CHANGED,0,"));
        assertTrue(csv.contains("3,ADDED,"));
        try (var marked = open(zip.get("annotated.pdf"))) {
            assertEquals(1, marked.getPage(1).getAnnotations().size());
            assertTrue(marked.getPage(0).getAnnotations().isEmpty());
        }
    }

    @Test
    void respectsToleranceOnRotatedPages() throws Exception {
        var tool = new R51PdfDiffTool();
        byte[] first, second;
        try (var doc = open(sample(""))) {
            var p = doc.getPage(0);
            p.setRotation(90);
            first = save(doc);
            try (var out = overlay(doc, p)) {
                out.setNonStrokingColor(0.97f);
                out.addRect(10, 10, 40, 40);
                out.fill();
            }
            second = save(doc);
        }
        for (int tolerance : List.of(0, 10)) {
            var settings =
                    new Settings(
                            Map.of(
                                    "baseline_doc_sha256",
                                    sha(first),
                                    "candidate_doc_sha256",
                                    sha(second),
                                    "render_dpi",
                                    72,
                                    "diff_mode",
                                    "PIXEL_ONLY",
                                    "tolerance_pct",
                                    tolerance),
                            "actor",
                            "now");
            var csv =
                    unzip(tool.produce(settings, List.of(first, second), "").bytes())
                            .get("comparison.csv");
            assertTrue(
                    new String(csv, StandardCharsets.UTF_8)
                            .contains(tolerance == 0 ? "1,CHANGED," : "1,UNCHANGED,"));
        }
    }

    @Test
    void comparesSharedWidthAndMarksGeometryWithoutPhantomPixels() throws Exception {
        byte[] narrow, wide;
        try (var doc = open(sample(""))) {
            narrow = save(doc);
            doc.getPage(0).setMediaBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(340, 360));
            wide = save(doc);
        }
        for (var inputs : List.of(List.of(narrow, wide), List.of(wide, narrow))) {
            var config =
                    new Settings(
                            Map.of(
                                    "baseline_doc_sha256",
                                    sha(inputs.getFirst()),
                                    "candidate_doc_sha256",
                                    sha(inputs.getLast()),
                                    "render_dpi",
                                    72,
                                    "tolerance_pct",
                                    0,
                                    "diff_mode",
                                    "PIXEL_ONLY"),
                            "editor",
                            "2026-12-23T00:00:00Z");
            var report = unzip(new R51PdfDiffTool().produce(config, inputs, "").bytes());
            assertTrue(
                    new String(report.get("comparison.csv"), StandardCharsets.UTF_8)
                            .contains("1,CHANGED,0,0,0,false,false,true"));
        }
    }
}
