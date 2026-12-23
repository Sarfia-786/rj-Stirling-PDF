package stirling.software.SPDF.r63binder;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.multipdf.LayerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile;
import org.apache.pdfbox.util.Matrix;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;
import stirling.software.SPDF.platform.documents.PdfIndex;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R63BinderTool implements DocumentTool {
    public String route() {
        return "portfolio-closing-binder-assembler";
    }

    public String table() {
        return "rj_stirling_pdf_closing_binders_f63";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        require(
                files.size() == s.number("document_count"),
                "Select all documents in the saved order.");
        String title = s.text("binder_title"), mode = s.text("binder_mode");
        List<PdfIndex.Entry> entries = new ArrayList<>();
        Map<String, byte[]> archive = new LinkedHashMap<>();
        Map<String, PDComplexFileSpecification> attachments = new TreeMap<>();
        var manifest = new StringBuilder("section,file,original_pages,sha256\n");
        var html =
                new StringBuilder(
                        "<!doctype html><meta charset=utf-8><title>Binder</title><h1>Documents</h1><ol>");
        try (var binder = new PDDocument()) {
            for (int i = 0; i < files.size(); i++) {
                String label = String.format(Locale.ROOT, "Exhibit %03d", i + 1),
                        filename = label.replace(' ', '-') + ".pdf";
                byte[] raw = files.get(i);
                try (var source = open(raw, true)) {
                    require(
                            binder.getNumberOfPages() + source.getNumberOfPages() <= 1000,
                            "Binder exceeds 1,000 pages.");
                    manifest.append(i + 1)
                            .append(',')
                            .append(filename)
                            .append(',')
                            .append(source.getNumberOfPages())
                            .append(',')
                            .append(sha(raw))
                            .append('\n');
                    if (mode.equals("HYPERLINKED_ZIP")) {
                        archive.put(filename, raw);
                        html.append("<li><a href=\"")
                                .append(filename)
                                .append("\">")
                                .append(label)
                                .append("</a></li>");
                    }
                    if (mode.equals("PDF_PORTFOLIO")
                            || !source.getSignatureDictionaries().isEmpty())
                        attachments.put(
                                filename, attachment(binder, filename, raw, "application/pdf"));
                    entries.add(new PdfIndex.Entry(label, binder.getNumberOfPages(), 1));
                    if (s.flag("include_cover_tabs")) {
                        var tab = new PDPage(PDRectangle.LETTER);
                        binder.addPage(tab);
                        try (var out = overlay(binder, tab)) {
                            text(out, title, 48, 640, 20, 510);
                            text(out, label, 48, 580, 30, 510);
                        }
                    }
                    var layer = new LayerUtility(binder);
                    for (int j = 0; j < source.getNumberOfPages(); j++) {
                        var page = new PDPage(PDRectangle.LETTER);
                        binder.addPage(page);
                        var form = layer.importPageAsForm(source, j);
                        float w = width(source.getPage(j)),
                                h = height(source.getPage(j)),
                                scale = Math.min(576 / w, 744 / h);
                        try (var out = overlay(binder, page)) {
                            out.transform(
                                    new Matrix(
                                            scale,
                                            0,
                                            0,
                                            scale,
                                            (612 - w * scale) / 2,
                                            (792 - h * scale) / 2));
                            out.drawForm(form);
                        }
                    }
                }
            }
            byte[] csv = utf8(manifest.toString());
            attachments.put("manifest.csv", attachment(binder, "manifest.csv", csv, "text/csv"));
            var tree = new PDEmbeddedFilesNameTreeNode();
            tree.setNames(attachments);
            var names = new PDDocumentNameDictionary(binder.getDocumentCatalog());
            names.setEmbeddedFiles(tree);
            binder.getDocumentCatalog().setNames(names);
            if (mode.equals("PDF_PORTFOLIO")) {
                var collection = new COSDictionary();
                collection.setName(COSName.TYPE, "Collection");
                collection.setName("View", "D");
                binder.getDocumentCatalog().getCOSObject().setItem("Collection", collection);
            }
            PdfIndex.insert(binder, title, entries);
            for (int p = 0; p < binder.getNumberOfPages(); p++)
                try (var out = overlay(binder, binder.getPage(p))) {
                    String label =
                            s.flag("include_bates_index")
                                    ? String.format(Locale.ROOT, "BINDER-%06d", p + 1)
                                    : Integer.toString(p + 1);
                    text(out, label, 475, 9, 10, 120);
                }
            if (mode.equals("HYPERLINKED_ZIP")) {
                archive.put("manifest.csv", csv);
                archive.put("binder.pdf", save(binder));
                archive.put(
                        "index.html",
                        utf8(
                                html.append("</ol><a href=\"binder.pdf\">Open binder</a>")
                                        .toString()));
                return bundle("closing", archive);
            }
            return pdf("binder", binder);
        }
    }

    private PDComplexFileSpecification attachment(
            PDDocument doc, String name, byte[] raw, String mime) throws IOException {
        var spec = new PDComplexFileSpecification();
        spec.setFile(name);
        spec.setFileUnicode(name);
        var data = new PDEmbeddedFile(doc, new ByteArrayInputStream(raw));
        data.setSubtype(mime);
        data.setSize(raw.length);
        spec.setEmbeddedFile(data);
        spec.setEmbeddedFileUnicode(data);
        return spec;
    }
}
