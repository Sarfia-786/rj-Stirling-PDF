package stirling.software.SPDF.r42bates;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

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

    @Test
    void rejectsAlreadyStampedInputsAndWrongRange() throws Exception {
        var tool = new R42BatesTool();
        var settings =
                new Settings(
                        Map.of(
                                "matter_code",
                                "Test",
                                "include_slip_sheets",
                                false,
                                "start_number",
                                10L,
                                "zero_pad_width",
                                4,
                                "bates_prefix",
                                "REC",
                                "end_bates_label",
                                "REC-0010",
                                "stamp_position",
                                "TOP_LEFT",
                                "page_count",
                                1),
                        "actor",
                        "now");
        var zip = unzip(tool.produce(settings, List.of(sample("Page")), "").bytes());
        assertThrows(
                InvalidDocument.class,
                () -> tool.produce(settings, List.of(zip.get("exhibits.pdf")), ""));
        assertThrows(
                InvalidDocument.class,
                () -> tool.produce(settings, List.of(sample("One", "Two")), ""));
    }
}
