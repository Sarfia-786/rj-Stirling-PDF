package stirling.software.SPDF.r55acroform;

import static org.junit.jupiter.api.Assertions.*;
import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.util.List;
import java.util.Map;

import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.platform.documents.DocumentFlow;
import stirling.software.SPDF.platform.documents.DocumentTool.Settings;

class R55AcroFormDocumentTest extends DocumentFlow {
    private final Class<?>[] beans = {
        R55AcroFormController.class,
        R55AcroFormService.class,
        R55AcroFormRepository.class,
        R55AcroFormTool.class
    };

    @Test
    void processesAuthorizedFilesAndReplaysAfterRestart() throws Exception {

        String fields =
                "[{\"name\":\"Email\",\"page\":1,\"x\":20,\"y\":50,\"width\":220,\"height\":24,\"value\":\"buyer@example.org\",\"required\":true}]";
        byte[] interactive =
                verify(
                        beans,
                        Map.of(
                                "formName",
                                "Contact",
                                "fieldCount",
                                1,
                                "flattenMode",
                                "KEEP_INTERACTIVE",
                                "enableCalculationJs",
                                false,
                                "schemaSha256",
                                sha(fields)),
                        List.of(sample("Application")),
                        fields);
        try (var form = open(interactive)) {
            var field = form.getDocumentCatalog().getAcroForm().getField("Email");
            assertTrue(field.isRequired());
            assertEquals("buyer@example.org", field.getValueAsString());
            assertNotNull(field.getWidgets().getFirst().getNormalAppearanceStream());
        }
        var tool = new R55AcroFormTool();
        var config =
                new Settings(
                        Map.of(
                                "enable_calculation_js",
                                false,
                                "schema_sha256",
                                sha(fields),
                                "field_count",
                                1,
                                "flatten_mode",
                                "FLATTEN_APPEARANCE"),
                        "actor",
                        "now");
        var bytes = tool.produce(config, List.of(interactive), fields).bytes();
        try (var flat = open(bytes)) {
            assertTrue(flat.getPage(0).getAnnotations().isEmpty());
            assertTrue(new PDFTextStripper().getText(flat).contains("buyer@example.org"));
        }
        assertThrows(InvalidDocument.class, () -> tool.produce(config, List.of(interactive), "[]"));
    }

    @Test
    void rejectsEmptyRequiredFieldAndProtectedSignature() throws Exception {
        var tool = new R55AcroFormTool();
        String fields =
                "[{\"name\":\"Name\",\"page\":1,\"x\":20,\"y\":20,\"width\":200,\"height\":24,\"value\":\"\",\"required\":true}]";
        var config =
                new Settings(
                        Map.of(
                                "enable_calculation_js",
                                false,
                                "schema_sha256",
                                sha(fields),
                                "field_count",
                                1,
                                "flatten_mode",
                                "KEEP_INTERACTIVE"),
                        "actor",
                        "now");
        assertThrows(
                InvalidDocument.class, () -> tool.produce(config, List.of(sample("Form")), fields));
        try (var doc = open(sample("Form"))) {
            var form = new org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm(doc);
            doc.getDocumentCatalog().setAcroForm(form);
            var signature = new org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField(form);
            form.getFields().add(signature);
            String filled = fields.replace("true", "false");
            var signed =
                    new Settings(
                            Map.of(
                                    "enable_calculation_js",
                                    false,
                                    "schema_sha256",
                                    sha(filled),
                                    "field_count",
                                    1,
                                    "flatten_mode",
                                    "KEEP_INTERACTIVE"),
                            "actor",
                            "now");
            var bytes = save(doc);
            assertThrows(InvalidDocument.class, () -> tool.produce(signed, List.of(bytes), filled));
        }
    }
}
