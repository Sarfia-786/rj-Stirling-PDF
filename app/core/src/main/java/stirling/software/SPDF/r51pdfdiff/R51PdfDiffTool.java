package stirling.software.SPDF.r51pdfdiff;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R51PdfDiffTool implements DocumentTool {
    public String route() {
        return "pixel-structural-pdf-diff-comparator";
    }

    public String table() {
        return "rj_stirling_pdf_diff_jobs_f51";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        require(files.size() == 2, "Select baseline and candidate.");
        require(
                sha(files.getFirst()).equalsIgnoreCase(s.text("baseline_doc_sha256"))
                        && sha(files.getLast()).equalsIgnoreCase(s.text("candidate_doc_sha256")),
                "Original digests do not match.");
        boolean pixel = !s.text("diff_mode").equals("STRUCTURAL_DOM"),
                structure = !s.text("diff_mode").equals("PIXEL_ONLY");
        var report =
                new StringBuilder(
                        "page,state,changed_pixels,text_lines_removed,text_lines_added,fonts_changed,annotations_changed,geometry_changed\n");
        try (var left = open(files.getFirst(), true);
                var right = open(files.getLast(), true);
                var marked = new PDDocument()) {
            int count = Math.max(left.getNumberOfPages(), right.getNumberOfPages());
            for (int i = 0; i < count; i++) {
                boolean added = i >= left.getNumberOfPages(),
                        removed = i >= right.getNumberOfPages();
                var ref = (removed ? left : right).getPage(i);
                var page = marked.importPage(ref);
                page.setResources(ref.getResources());
                String state = added ? "ADDED" : removed ? "REMOVED" : "UNCHANGED";
                long pixels = 0;
                int cut = 0, insert = 0;
                boolean fonts = false, annotations = false, geometry = false;
                if (!added && !removed) {
                    var a = left.getPage(i);
                    var b = right.getPage(i);
                    geometry =
                            a.getRotation() != b.getRotation()
                                    || !a.getCropBox().toString().equals(b.getCropBox().toString());
                    if (structure) {
                        var first = lines(left, i);
                        var last = lines(right, i);
                        int common = commonLines(first, last);
                        cut = first.size() - common;
                        insert = last.size() - common;
                        fonts = !fonts(a).equals(fonts(b));
                        annotations = !notes(a).equals(notes(b));
                    }
                    if (pixel) {
                        BufferedImage x = render(left, i, s.number("render_dpi")),
                                y = render(right, i, s.number("render_dpi"));
                        int threshold = 255 * s.number("tolerance_pct") / 100;
                        int minX = x.getWidth(), minY = x.getHeight(), maxX = 0, maxY = 0;
                        if (x.getWidth() != y.getWidth() || x.getHeight() != y.getHeight())
                            geometry = true;
                        int columns = Math.min(x.getWidth(), y.getWidth());
                        int rows = Math.min(x.getHeight(), y.getHeight());
                        int[] baseline = new int[columns], candidate = new int[columns];
                        for (int py = 0; py < rows; py++) {
                            readRow(x, py, baseline);
                            readRow(y, py, candidate);
                            int firstChange = java.util.Arrays.mismatch(baseline, candidate);
                            if (firstChange < 0) continue;
                            for (int px = firstChange; px < columns; px++) {
                                int l = baseline[px], r = candidate[px];
                                if (l != r && different(l, r, threshold)) {
                                    pixels++;
                                    minX = Math.min(minX, px);
                                    minY = Math.min(minY, py);
                                    maxX = Math.max(maxX, px + 1);
                                    maxY = Math.max(maxY, py + 1);
                                }
                            }
                        }
                        if (pixels > 0)
                            try (var out = overlay(marked, page)) {
                                out.setStrokingColor(1f, 0f, 0f);
                                out.setLineWidth(2);
                                float dx = width(page) / y.getWidth(),
                                        dy = height(page) / y.getHeight();
                                out.addRect(
                                        minX * dx,
                                        height(page) - maxY * dy,
                                        (maxX - minX) * dx,
                                        (maxY - minY) * dy);
                                out.stroke();
                            }
                    }
                    if (geometry || fonts || annotations || pixels > 0 || cut + insert > 0)
                        state = "CHANGED";
                }
                if (!state.equals("UNCHANGED")) {
                    var note = new PDAnnotationText();
                    note.setContents(
                            state + " | pixels " + pixels + " | lines -" + cut + " +" + insert);
                    note.setRectangle(
                            new PDRectangle(
                                    page.getCropBox().getLowerLeftX() + 3,
                                    page.getCropBox().getLowerLeftY() + 3,
                                    16,
                                    16));
                    page.getAnnotations().add(note);
                }
                report.append(i + 1)
                        .append(',')
                        .append(state)
                        .append(',')
                        .append(pixels)
                        .append(',')
                        .append(cut)
                        .append(',')
                        .append(insert)
                        .append(',')
                        .append(fonts)
                        .append(',')
                        .append(annotations)
                        .append(',')
                        .append(geometry)
                        .append('\n');
            }
            return bundle(
                    "comparison",
                    Map.of(
                            "comparison.csv",
                            utf8(report.toString()),
                            "annotated.pdf",
                            save(marked)));
        }
    }

    private static void readRow(BufferedImage image, int y, int[] row) {
        // PDFRenderer normally returns packed RGB. Copy only the shared page width.
        if (image.getType() == BufferedImage.TYPE_INT_RGB)
            image.getRaster().getDataElements(0, y, row.length, 1, row);
        else image.getRGB(0, y, row.length, 1, row, 0, row.length);
    }

    private boolean different(int a, int b, int tolerance) {
        for (int k = 0; k <= 16; k += 8)
            if (Math.abs((a >> k & 255) - (b >> k & 255)) > tolerance) return true;
        return false;
    }

    private List<String> lines(PDDocument d, int index) throws IOException {
        var reader = new PDFTextStripper();
        reader.setStartPage(index + 1);
        reader.setEndPage(index + 1);
        reader.setSortByPosition(true);
        return reader.getText(d).lines().toList();
    }

    private int commonLines(List<String> a, List<String> b) {
        require((long) a.size() * b.size() <= 4000000, "Too many text lines.");
        int[] row = new int[b.size() + 1];
        for (String line : a) {
            int last = 0;
            for (int j = 1; j <= b.size(); j++) {
                int old = row[j];
                row[j] = line.equals(b.get(j - 1)) ? last + 1 : Math.max(row[j], row[j - 1]);
                last = old;
            }
        }
        return row[b.size()];
    }

    private Set<String> fonts(PDPage p) throws IOException {
        Set<String> result = new TreeSet<>();
        if (p.getResources() != null)
            for (var key : p.getResources().getFontNames()) {
                var font = p.getResources().getFont(key);
                if (font != null) result.add(font.getName() + " " + font.getSubType());
            }
        return result;
    }

    private List<String> notes(PDPage p) throws IOException {
        List<String> result = new ArrayList<>();
        for (var a : p.getAnnotations())
            result.add(a.getSubtype() + " " + a.getContents() + " " + a.getRectangle());
        Collections.sort(result);
        return result;
    }
}
