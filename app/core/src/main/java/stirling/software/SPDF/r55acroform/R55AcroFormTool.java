package stirling.software.SPDF.r55acroform;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceCharacteristicsDictionary;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R55AcroFormTool implements DocumentTool {
    public String route() {
        return "interactive-acroform-builder-flatten";
    }

    public String table() {
        return "rj_stirling_pdf_acroform_templates_f55";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        require(!s.flag("enable_calculation_js"), "Disable calculation scripts before compiling.");
        require(
                sha(options).equalsIgnoreCase(s.text("schema_sha256")),
                "Fields do not match the saved schema.");
        Field[] fields;
        try {
            fields = new tools.jackson.databind.ObjectMapper().readValue(options, Field[].class);
        } catch (tools.jackson.core.JacksonException e) {
            throw new InvalidDocument("Expected a JSON array of field definitions.");
        }
        require(fields != null && fields.length == s.number("field_count"), "Check field count.");
        try (var doc = open(one(files))) {
            var catalog = doc.getDocumentCatalog();
            var form = catalog.getAcroForm();
            if (form == null) {
                form = new PDAcroForm(doc);
                catalog.setAcroForm(form);
            }
            require(
                    !form.hasXFA() && !form.isSignaturesExist(),
                    "Cannot edit protected or XFA forms.");
            for (var existing : form.getFieldTree())
                require(!(existing instanceof PDSignatureField), "Signature fields are protected.");
            var resources = form.getDefaultResources();
            if (resources == null) {
                resources = new PDResources();
                form.setDefaultResources(resources);
            }
            try (InputStream stream =
                    PDDocument.class.getResourceAsStream(
                            "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
                var face = PDType0Font.load(doc, Objects.requireNonNull(stream), false);
                String appearance = "/" + resources.add(face).getName() + " 11 Tf 0 g";
                if (form.getDefaultAppearance() == null) form.setDefaultAppearance(appearance);
                form.setNeedAppearances(false);
                Set<String> names = new HashSet<>();
                for (Field field : fields) {
                    require(
                            field != null
                                    && field.name() != null
                                    && field.name().matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                                    && names.add(field.name()),
                            "Supply unique field names.");
                    require(
                            field.page() >= 1 && field.page() <= doc.getNumberOfPages(),
                            "Unknown field page.");
                    var page = doc.getPage(field.page() - 1);
                    require(
                            field.width() >= 12
                                    && field.height() >= 12
                                    && field.x() >= 0
                                    && field.y() >= 0
                                    && field.x() + field.width() <= width(page)
                                    && field.y() + field.height() <= height(page),
                            "Field outside crop box.");
                    String value = field.value() == null ? "" : field.value();
                    require(
                            value.length() <= 2048 && (!field.required() || !value.isBlank()),
                            "A required value is missing or too long.");
                    var prior = form.getField(field.name());
                    require(
                            prior == null
                                    || (prior instanceof PDTextField
                                            && !prior.isReadOnly()
                                            && prior.getWidgets().size() == 1),
                            "Cannot overwrite this field.");
                    PDTextField input = prior == null ? new PDTextField(form) : (PDTextField) prior;
                    input.setPartialName(field.name());
                    input.setDefaultAppearance(appearance);
                    input.setRequired(field.required());
                    if (prior == null) form.getFields().add(input);
                    var widget = input.getWidgets().getFirst();
                    if (prior != null)
                        for (var old : doc.getPages())
                            old.getAnnotations()
                                    .removeIf(a -> a.getCOSObject() == widget.getCOSObject());
                    var m = display(page);
                    var a = m.transformPoint(field.x(), field.y());
                    var b = m.transformPoint(field.x() + field.width(), field.y() + field.height());
                    widget.setRectangle(
                            new PDRectangle(
                                    Math.min(a.x, b.x),
                                    Math.min(a.y, b.y),
                                    Math.abs(a.x - b.x),
                                    Math.abs(a.y - b.y)));
                    var style = new PDAppearanceCharacteristicsDictionary(new COSDictionary());
                    style.setRotation(page.getRotation());
                    widget.setAppearanceCharacteristics(style);
                    widget.setPrinted(true);
                    widget.setPage(page);
                    page.getAnnotations().add(widget);
                    input.setValue(value);
                }
            }
            String mode = s.text("flatten_mode");
            if (!mode.equals("KEEP_INTERACTIVE")) {
                for (var field : form.getFieldTree())
                    require(
                            !field.isRequired() || !field.getValueAsString().isBlank(),
                            "A required field is empty.");
                form.flatten();
                if (mode.equals("FLATTEN_RASTER_LOCK"))
                    try (var locked = new PDDocument()) {
                        for (int i = 0; i < doc.getNumberOfPages(); i++) {
                            var original = doc.getPage(i);
                            var page =
                                    new PDPage(new PDRectangle(width(original), height(original)));
                            locked.addPage(page);
                            try (var out = overlay(locked, page)) {
                                out.drawImage(
                                        LosslessFactory.createFromImage(
                                                locked, render(doc, i, 144)),
                                        0,
                                        0,
                                        width(page),
                                        height(page));
                            }
                        }
                        return pdf("locked", locked);
                    }
            }
            return pdf("form", doc);
        }
    }

    record Field(
            String name,
            int page,
            float x,
            float y,
            float width,
            float height,
            String value,
            boolean required) {}
}
