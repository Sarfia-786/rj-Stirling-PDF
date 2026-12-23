package stirling.software.SPDF.r51pdfdiff;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.*;
import org.apache.pdfbox.pdmodel.interactive.annotation.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;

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
}
