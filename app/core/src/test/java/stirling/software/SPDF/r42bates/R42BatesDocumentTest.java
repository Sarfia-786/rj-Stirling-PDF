package stirling.software.SPDF.r42bates;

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

class R42BatesDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R42BatesController.class,
        R42BatesService.class,
        R42BatesRepository.class,
        R42BatesTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        var zip =
                unzip(
                        verify(
                                beans,
                                Map.of(
                                        "matterCode",
                                        "CASE",
                                        "batesPrefix",
                                        "LEGAL",
                                        "startNumber",
                                        9999,
                                        "pageCount",
                                        2,
                                        "zeroPadWidth",
                                        4,
                                        "stampPosition",
                                        "BOTTOM_RIGHT",
                                        "includeSlipSheets",
                                        true,
                                        "status",
                                        "QUEUED"),
                                List.of(sample("First"), sample("Second")),
                                ""));
        String csv = new String(zip.get("index.csv"), StandardCharsets.UTF_8);
        assertTrue(csv.contains("1,1,2,LEGAL-9999,"));
        assertTrue(csv.contains("2,1,4,LEGAL-10000,"));
        try (var result = open(zip.get("exhibits.pdf"))) {
            assertEquals(4, result.getNumberOfPages());
            assertTrue(new PDFTextStripper().getText(result).contains("Exhibit 2"));
            assertEquals("LEGAL-10000", result.getPage(3).getCOSObject().getString("RJBates"));
        }
    }
}
