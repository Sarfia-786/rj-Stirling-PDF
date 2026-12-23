package stirling.software.SPDF.r53metascrub;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFileAttachment;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R53MetaScrubTool implements DocumentTool {
    public String route() {
        return "metadata-xmp-js-embedded-file-scrub";
    }

    public String table() {
        return "rj_stirling_pdf_metadata_scrubs_f53";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        try (var doc = open(one(files))) {
            boolean strict = !s.text("scrub_level").equals("STANDARD");
            boolean xmp = strict || s.flag("strip_xmp"),
                    active = strict || s.flag("strip_javascript"),
                    embedded = strict || s.flag("strip_embedded_files");
            boolean annotations =
                    s.flag("strip_annotations") || s.text("scrub_level").equals("FORENSIC_ZERO");
            doc.getDocument().getTrailer().removeItem(COSName.INFO);
            doc.getDocument().getTrailer().removeItem(COSName.ID);
            for (var page : doc.getPages()) {
                List<PDAnnotation> kept = new ArrayList<>();
                for (var a : page.getAnnotations()) {
                    if (embedded && a instanceof PDAnnotationFileAttachment) continue;
                    if (!annotations || a instanceof PDAnnotationWidget) kept.add(a);
                }
                page.setAnnotations(kept);
            }
            Set<String> drop = new HashSet<>(List.of("PieceInfo", "LastModified"));
            if (xmp) drop.addAll(List.of("Metadata", "SpiderInfo"));
            if (embedded)
                drop.addAll(
                        List.of(
                                "EmbeddedFiles",
                                "EF",
                                "AF",
                                "Collection",
                                "RF",
                                "FS",
                                "RichMediaContent",
                                "Sound",
                                "Movie"));
            if (active)
                drop.addAll(
                        List.of(
                                "JavaScript",
                                "JS",
                                "AA",
                                "OpenAction",
                                "XFA",
                                "RichMediaSettings",
                                "PresSteps"));
            var queue = new ArrayDeque<COSBase>();
            Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            queue.add(doc.getDocumentCatalog().getCOSObject());
            while (!queue.isEmpty()) {
                COSBase node = queue.removeFirst();
                if (!seen.add(node)) continue;
                require(seen.size() < 500000, "Object graph too large.");
                if (node instanceof COSDictionary d) {
                    if (active
                            && Set.of(
                                            "JavaScript",
                                            "Launch",
                                            "URI",
                                            "SubmitForm",
                                            "ImportData",
                                            "GoToR",
                                            "GoToE",
                                            "Rendition",
                                            "Movie",
                                            "Sound")
                                    .contains(d.getNameAsString(COSName.S, ""))) {
                        d.clear();
                        continue;
                    }
                    if (embedded && "EmbeddedFile".equals(d.getNameAsString(COSName.TYPE)))
                        throw new InvalidDocument(
                                "An attachment remains outside the standard file tree.");
                    for (COSName k : new ArrayList<>(d.keySet())) {
                        if (drop.contains(k.getName())) d.removeItem(k);
                        else add(queue, d.getDictionaryObject(k));
                    }
                } else if (node instanceof COSArray a)
                    for (int i = 0; i < a.size(); i++) add(queue, a.getObject(i));
            }
            return pdf("scrubbed", doc);
        }
    }

    private void add(Deque<COSBase> queue, COSBase item) {
        if (item instanceof COSDictionary || item instanceof COSArray) queue.addLast(item);
    }
}
