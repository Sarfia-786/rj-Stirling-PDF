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

    private byte[] compile(byte[] source, String changes, int count, String mode) throws Exception {
        var config =
                new Settings(
                        Map.of(
                                "enable_calculation_js",
                                false,
                                "schema_sha256",
                                sha(changes),
                                "field_count",
                                count,
                                "flatten_mode",
                                mode),
                        "actor",
                        "now");
        return new R55AcroFormTool().produce(config, List.of(source), changes).bytes();
    }

    @Test
    void updatesAndRemovesOnlyNamedFieldsAndFlattensCheckedAppearance() throws Exception {
        String box =
                """
          {"name":"Consent","kind":"checkbox","required":true,"page":1,"x":36,"y":90,"width":20,"height":20,"value":"Yes"}
          """;
        String text =
                """
          {"name":"FullName","page":1,"x":36,"y":160,"width":190,"height":20,"required":false,"value":"Sofía"}
          """;
        String keep = "KEEP_INTERACTIVE";
        byte[] source = sample("Agreement");
        byte[] created = compile(source, "[" + box + "," + text + "]", 2, keep);
        try (var doc = open(created)) {
            var form = doc.getDocumentCatalog().getAcroForm();
            assertEquals("Yes", form.getField("Consent").getValueAsString());
            assertEquals("Sofía", form.getField("FullName").getValueAsString());
            assertEquals(2, doc.getPage(0).getAnnotations().size());
        }
        String toggle = box.replace("true", "false").replace("Yes", "Off");
        byte[] updated =
                compile(
                        created,
                        "[" + toggle + ",{\"kind\":\"delete\",\"name\":\"FullName\"}]",
                        2,
                        keep);
        try (var doc = open(updated)) {
            var form = doc.getDocumentCatalog().getAcroForm();
            assertNull(form.getField("FullName"));
            assertEquals("Off", form.getField("Consent").getValueAsString());
            assertEquals(1, doc.getPage(0).getAnnotations().size());
        }
        byte[] flat = compile(updated, "[" + box + "]", 1, "FLATTEN_APPEARANCE");
        try (var doc = open(flat)) {
            assertTrue(doc.getPage(0).getAnnotations().isEmpty());
            var pixels = render(doc, 0, 72);
            int ink = 0;
            for (int x = 38; x < 54; x++)
                for (int y = 252; y < 268; y++) if ((pixels.getRGB(x, y) & 0xff) < 128) ink++;
            assertTrue(ink > 12);
        }
        assertThrows(
                InvalidDocument.class,
                () -> compile(source, "[" + box.replace("Yes", "Off") + "]", 1, keep));
        assertThrows(
                InvalidDocument.class,
                () -> compile(source, "[{\"kind\":\"delete\",\"name\":\"Missing\"}]", 1, keep));
    }
}
