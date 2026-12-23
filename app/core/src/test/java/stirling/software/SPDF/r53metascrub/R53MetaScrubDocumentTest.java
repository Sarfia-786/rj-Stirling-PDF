package stirling.software.SPDF.r53metascrub;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFileAttachment;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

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

    @Test
    void retainsSafeFormsAndRemovesEmbeddedNameTree() throws Exception {
        var tool = new R53MetaScrubTool();
        byte[] original;
        try (var doc = open(sample("Application"))) {
            var form = new org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm(doc);
            doc.getDocumentCatalog().setAcroForm(form);
            var field = new org.apache.pdfbox.pdmodel.interactive.form.PDTextField(form);
            field.setPartialName("Customer");
            form.getFields().add(field);
            var spec =
                    new org.apache.pdfbox.pdmodel.common.filespecification
                            .PDComplexFileSpecification();
            spec.setFile("private.txt");
            spec.setEmbeddedFile(
                    new org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile(
                            doc, new java.io.ByteArrayInputStream(utf8("test payload"))));
            var tree = new org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode();
            tree.setNames(Map.of("private.txt", spec));
            var names =
                    new org.apache.pdfbox.pdmodel.PDDocumentNameDictionary(
                            doc.getDocumentCatalog());
            names.setEmbeddedFiles(tree);
            doc.getDocumentCatalog().setNames(names);
            original = save(doc);
        }
        var settings =
                new Settings(
                        Map.of("scrub_level", "PARANOID", "strip_annotations", false),
                        "actor",
                        "now");
        try (var clean = open(tool.produce(settings, List.of(original), "").bytes())) {
            assertNull(clean.getDocumentCatalog().getNames().getEmbeddedFiles());
            assertNotNull(clean.getDocumentCatalog().getAcroForm().getField("Customer"));
        }
    }
}
