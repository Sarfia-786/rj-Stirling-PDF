package stirling.software.SPDF.r66pageclean;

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
}
