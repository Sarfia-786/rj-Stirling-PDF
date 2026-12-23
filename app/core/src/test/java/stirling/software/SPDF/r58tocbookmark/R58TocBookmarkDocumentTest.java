package stirling.software.SPDF.r58tocbookmark;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.*;
import java.util.*;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.*;
import org.apache.pdfbox.pdmodel.interactive.annotation.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;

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
}
