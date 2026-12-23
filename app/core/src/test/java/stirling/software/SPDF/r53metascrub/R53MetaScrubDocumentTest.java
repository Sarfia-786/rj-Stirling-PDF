package stirling.software.SPDF.r53metascrub;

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

class R53MetaScrubDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R53MetaScrubController.class,
        R53MetaScrubService.class,
        R53MetaScrubRepository.class,
        R53MetaScrubTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        byte[] raw;
        try (var doc = open(sample("Keep this text"))) {
            doc.getDocumentInformation().setAuthor("Private Author");
            var catalog = doc.getDocumentCatalog();
            var metadata = new PDMetadata(doc);
            metadata.importXMPMetadata(utf8("old metadata"));
            catalog.setMetadata(metadata);
            catalog.setOpenAction(
                    new org.apache.pdfbox.pdmodel.interactive.action.PDActionJavaScript("void 0"));
            var a = new PDAnnotationFileAttachment();
            a.setRectangle(new PDRectangle(10, 20, 30, 40));
            doc.getPage(0).getAnnotations().add(a);
            raw = save(doc);
        }
        byte[] cleaned =
                verify(
                        beans,
                        Map.of(
                                "profileName",
                                "Publish",
                                "stripXmp",
                                true,
                                "stripJavascript",
                                true,
                                "stripEmbeddedFiles",
                                true,
                                "stripAnnotations",
                                false,
                                "scrubLevel",
                                "STANDARD"),
                        List.of(raw),
                        "");
        try (var out = open(cleaned)) {
            assertNull(out.getDocumentInformation().getAuthor());
            assertNull(out.getDocumentCatalog().getMetadata());
            assertNull(out.getDocumentCatalog().getOpenAction());
            assertTrue(out.getPage(0).getAnnotations().isEmpty());
            assertEquals("Keep this text", new PDFTextStripper().getText(out).trim());
        }
    }
}
