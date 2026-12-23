package stirling.software.SPDF.r54preflight;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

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

    @Test
    void handlesEvenNupAndCropSheetDimensions() throws Exception {
        var tool = new R54PreflightTool("/usr/share/color/icc/ghostscript/default_cmyk.icc");
        for (String mode : List.of("CROP_BLEED", "NUP_2X1", "NUP_2X2")) {
            var config =
                    new Settings(
                            Map.of(
                                    "job_name",
                                    "test",
                                    "imposition_mode",
                                    mode,
                                    "bleed_mm",
                                    0,
                                    "color_space",
                                    "GRAYSCALE",
                                    "min_image_dpi",
                                    150),
                            "actor",
                            "now");
            try (var sheets =
                    open(tool.produce(config, List.of(sample("A", "B", "C", "D")), "").bytes())) {
                assertEquals(
                        mode.equals("NUP_2X2") ? 1 : mode.equals("NUP_2X1") ? 2 : 4,
                        sheets.getNumberOfPages());
                assertEquals(
                        mode.equals("CROP_BLEED") ? 300 : 624,
                        sheets.getPage(0).getTrimBox().getWidth(),
                        0.01);
            }
        }
    }
}
