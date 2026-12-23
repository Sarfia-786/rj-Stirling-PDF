package stirling.software.SPDF.r58tocbookmark;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

class R58TocBookmarkDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R58TocBookmarkController.class,
        R58TocBookmarkService.class,
        R58TocBookmarkRepository.class,
        R58TocBookmarkTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        var bytes =
                verify(
                        beans,
                        Map.of(
                                "templateName",
                                "Annual report",
                                "headerPattern",
                                "{{chapter}}",
                                "footerPattern",
                                "Page {{page}} of {{pages}}",
                                "tocDepth",
                                3,
                                "autoDetectHeadings",
                                true),
                        List.of(sample("Opening", "Summary")),
                        "");
        try (var doc = open(bytes)) {
            assertEquals(3, doc.getNumberOfPages());
            var link = (PDAnnotationLink) doc.getPage(0).getAnnotations().get(1);
            assertEquals(2, ((PDPageDestination) link.getDestination()).retrievePageNumber());
            var root = doc.getDocumentCatalog().getDocumentOutline();
            assertEquals("Opening", root.getFirstChild().getTitle());
            assertEquals("Summary", root.getLastChild().getTitle());
            assertTrue(new PDFTextStripper().getText(doc).contains("Page 3 of 3"));
        }
    }

    @Test
    void linksSecondIndexSheetToFinalPage() throws Exception {
        var tool = new R58TocBookmarkTool();
        var config =
                new Settings(
                        Map.of(
                                "template_name",
                                "Index",
                                "header_pattern",
                                "{{title}}",
                                "footer_pattern",
                                "{{page}}",
                                "toc_depth",
                                1,
                                "auto_detect_headings",
                                false,
                                "tenant_id",
                                "tenant"),
                        "actor",
                        "now");
        byte[] source = sample(java.util.Collections.nCopies(31, "Content").toArray(String[]::new));
        try (var doc = open(tool.produce(config, List.of(source), "").bytes())) {
            assertEquals(33, doc.getNumberOfPages());
            var link = (PDAnnotationLink) doc.getPage(1).getAnnotations().getFirst();
            assertEquals(32, ((PDPageDestination) link.getDestination()).retrievePageNumber());
        }
    }
}
