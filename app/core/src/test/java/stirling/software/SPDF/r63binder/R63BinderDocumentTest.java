package stirling.software.SPDF.r63binder;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.*;
import org.apache.pdfbox.pdmodel.interactive.annotation.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;

class R63BinderDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R63BinderController.class,
        R63BinderService.class,
        R63BinderRepository.class,
        R63BinderTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        var first = sample("Second");
        var next = sample("First");
        var result =
                verify(
                        beans,
                        Map.of(
                                "binderTitle",
                                "Closing",
                                "binderMode",
                                "PDF_PORTFOLIO",
                                "documentCount",
                                2,
                                "includeBatesIndex",
                                true,
                                "includeCoverTabs",
                                true),
                        List.of(first, next),
                        "");
        try (var doc = open(result)) {
            assertEquals(5, doc.getNumberOfPages());
            var names = doc.getDocumentCatalog().getNames().getEmbeddedFiles().getNames();
            assertArrayEquals(first, names.get("Exhibit-001.pdf").getEmbeddedFile().toByteArray());
            assertTrue(
                    new String(
                                    names.get("manifest.csv").getEmbeddedFile().toByteArray(),
                                    StandardCharsets.UTF_8)
                            .contains(sha(next)));
            var link = (PDAnnotationLink) doc.getPage(0).getAnnotations().get(1);
            assertEquals(3, ((PDPageDestination) link.getDestination()).retrievePageNumber());
            assertTrue(new PDFTextStripper().getText(doc).contains("BINDER-000005"));
        }
    }
}
