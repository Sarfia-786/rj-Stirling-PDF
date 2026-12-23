package stirling.software.SPDF.platform.documents;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;

/** Build the final page tree before resolving index links and outline destinations. */
public final class PdfIndex {
    private PdfIndex() {}

    public record Entry(String title, int page, int level) {}

    public static int insert(PDDocument doc, String title, List<Entry> entries) throws IOException {
        int pages = (entries.size() + 29) / 30;
        var outline = doc.getDocumentCatalog().getDocumentOutline();
        if (outline == null) {
            outline = new PDDocumentOutline();
            doc.getDocumentCatalog().setDocumentOutline(outline);
        }
        for (int i = 0; i < pages; i++)
            doc.getPages().insertBefore(new PDPage(PDRectangle.LETTER), doc.getPage(0));
        List<PDOutlineNode> stack = new ArrayList<>();
        stack.add(outline);
        for (int i = 0; i < pages; i++) {
            var p = doc.getPage(i);
            try (var out = overlay(doc, p)) {
                text(out, title, 42, 734, 23, 528);
                for (int j = i * 30; j < Math.min(entries.size(), i * 30 + 30); j++) {
                    Entry e = entries.get(j);
                    int depth = Math.min(e.level(), stack.size());
                    int index = e.page() + pages;
                    float y = 695 - 21 * (j % 30), x = 42 + 14 * (depth - 1);
                    text(out, e.title(), x, y, 12, 500 - x);
                    text(out, String.valueOf(index + 1), 525, y, 12, 43);
                    var dest = new PDPageFitDestination();
                    dest.setPage(doc.getPage(index));
                    var link = new PDAnnotationLink();
                    link.setRectangle(new PDRectangle(x, y - 3, 570 - x, 18));
                    link.setDestination(dest);
                    var border = new PDBorderStyleDictionary();
                    border.setWidth(0);
                    link.setBorderStyle(border);
                    p.getAnnotations().add(link);
                    var item = new PDOutlineItem();
                    item.setTitle(e.title());
                    item.setDestination(dest);
                    while (stack.size() > depth) stack.removeLast();
                    stack.getLast().addLast(item);
                    stack.add(item);
                }
            }
        }
        outline.openNode();
        return pages;
    }
}
