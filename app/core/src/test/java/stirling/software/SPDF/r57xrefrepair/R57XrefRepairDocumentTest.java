package stirling.software.SPDF.r57xrefrepair;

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

class R57XrefRepairDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R57XrefRepairController.class,
        R57XrefRepairService.class,
        R57XrefRepairRepository.class,
        R57XrefRepairTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        byte[] source = sample("Recovered", "Last page");
        int end = new String(source, StandardCharsets.ISO_8859_1).lastIndexOf("startxref");
        assertTrue(end > 0);
        var damaged = Arrays.copyOf(source, end);
        var zip =
                unzip(
                        verify(
                                beans,
                                Map.of(
                                        "sourceDocSha256",
                                        sha(damaged),
                                        "repairMode",
                                        "XREF_REBUILD",
                                        "linearizeOutput",
                                        Boolean.getBoolean("documents.test.linearize"),
                                        "recoveredObjectsCount",
                                        0),
                                List.of(damaged),
                                ""));
        try (var doc = open(zip.get("repaired.pdf"))) {
            assertEquals(2, doc.getNumberOfPages());
            assertTrue(new PDFTextStripper().getText(doc).contains("Last page"));
        }
        assertTrue(
                new String(zip.get("recovery.txt"), StandardCharsets.UTF_8)
                        .contains("Recovered pages 2"));
    }
}
