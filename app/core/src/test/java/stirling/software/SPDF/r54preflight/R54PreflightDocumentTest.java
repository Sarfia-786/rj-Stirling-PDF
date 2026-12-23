package stirling.software.SPDF.r54preflight;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.*;
import java.util.*;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.*;
import org.apache.pdfbox.pdmodel.interactive.annotation.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;

class R54PreflightDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R54PreflightController.class,
        R54PreflightService.class,
        R54PreflightRepository.class,
        R54PreflightTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        var source = sample("1", "2", "3");
        var bytes =
                verify(
                        beans,
                        Map.of(
                                "jobName",
                                "Saddle",
                                "impositionMode",
                                "BOOKLET_SADDLE",
                                "bleedMm",
                                3,
                                "colorSpace",
                                System.getProperty("documents.test.color", "SRGB"),
                                "minImageDpi",
                                150),
                        List.of(source),
                        "");
        try (var doc = open(bytes)) {
            assertEquals(2, doc.getNumberOfPages());
            assertEquals(1, doc.getDocumentCatalog().getOutputIntents().size());
            var p = doc.getPage(0);
            assertEquals(
                    6 * 72 / 25.4, p.getBleedBox().getWidth() - p.getTrimBox().getWidth(), 0.01);
            assertTrue(render(doc, 1, 48).getWidth() > 300);
        }
    }
}
