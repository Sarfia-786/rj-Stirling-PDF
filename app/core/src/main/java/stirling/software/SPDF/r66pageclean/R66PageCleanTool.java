package stirling.software.SPDF.r66pageclean;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;

import org.apache.pdfbox.cos.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.*;
import org.apache.pdfbox.pdmodel.graphics.image.*;
import org.apache.pdfbox.pdmodel.interactive.annotation.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.*;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R66PageCleanTool implements DocumentTool {
    public String route() {
        return "multi-page-blank-skew-dupe-cleaner";
    }

    public String table() {
        return "rj_stirling_pdf_page_cleaners_f66";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        try (var doc = open(one(files))) {
            String mode = s.text("dedup_mode");
            Map<Long, Set<String>> seen = new HashMap<>();
            List<Integer> drop = new ArrayList<>();
            var report = new StringBuilder("source,output,reason,correction_degrees\n");
            var reader = new PDFTextStripper();
            int retained = 0;
            for (int i = 0; i < doc.getNumberOfPages(); i++) {
                var page = doc.getPage(i);
                var image = render(doc, i, 96);
                reader.setStartPage(i + 1);
                reader.setEndPage(i + 1);
                String content = reader.getText(doc).strip();
                boolean protectedPage = !page.getAnnotations().isEmpty();
                var points = new ArrayList<java.awt.Point>();
                int area = image.getWidth() * image.getHeight(), ink = 0;
                var pixels = java.nio.ByteBuffer.allocate(4 * area);
                for (int y = 0; y < image.getHeight(); y++)
                    for (int x = 0; x < image.getWidth(); x++) {
                        int rgb = image.getRGB(x, y);
                        pixels.putInt(rgb);
                        if (Math.min(rgb >> 16 & 255, Math.min(rgb >> 8 & 255, rgb & 255)) < 248) {
                            ink++;
                            if (points.size() < 15000 && (x + y) % 3 == 0)
                                points.add(new java.awt.Point(x, y));
                        }
                    }
                boolean blank =
                        !protectedPage
                                && content.isEmpty()
                                && ink
                                        <= Math.min(
                                                area
                                                        * (100 - s.number("blank_threshold_pct"))
                                                        / 100,
                                                area / 50000);
                String signature =
                        sha(
                                image.getWidth()
                                        + "x"
                                        + image.getHeight()
                                        + ":"
                                        + sha(content)
                                        + ":"
                                        + sha(pixels.array()));
                // A matching perceptual hash only identifies candidates. Confirm pixels to protect
                // small edits.
                long bucket = mode.equals("PERCEPTUAL_PHASH") ? perceptual(image) : 0L;
                boolean duplicate =
                        !protectedPage
                                && !mode.equals("DISABLED")
                                && !seen.computeIfAbsent(bucket, key -> new HashSet<>())
                                        .add(signature);
                report.append(i + 1).append(',');
                if (blank && s.flag("drop_blank_pages") || duplicate) {
                    drop.add(i);
                    report.append(",")
                            .append(blank && s.flag("drop_blank_pages") ? "BLANK" : "DUPLICATE")
                            .append(",0\n");
                    continue;
                }
                double angle =
                        protectedPage || page.getRotation() != 0
                                ? 0
                                : estimate(
                                        points,
                                        s.number("max_skew_degrees"),
                                        image.getWidth(),
                                        image.getHeight());
                if (angle != 0) rotate(doc, page, angle);
                report.append(++retained).append(",KEPT,").append(angle).append('\n');
            }
            require(retained > 0, "Cleanup would remove every page.");
            Collections.reverse(drop);
            for (int index : drop) doc.removePage(index);
            return bundle(
                    "cleanup",
                    Map.of("cleaned.pdf", save(doc), "pages.csv", utf8(report.toString())));
        }
    }

    private long perceptual(BufferedImage image) {
        double[] dct = new double[64];
        long bits = 0;
        for (int y = 0; y < 32; y++)
            for (int x = 0; x < 32; x++) {
                double lum =
                        image.getRGB(x * image.getWidth() / 32, y * image.getHeight() / 32) & 255;
                for (int i = 1; i < 64; i++)
                    dct[i] +=
                            lum
                                    * Math.cos((2 * x + 1) * (i % 8) * Math.PI / 64)
                                    * Math.cos((2 * y + 1) * (i / 8) * Math.PI / 64);
            }
        var sorted = dct.clone();
        Arrays.sort(sorted);
        for (int i = 1; i < 64; i++) if (dct[i] > sorted[32]) bits |= 1L << i;
        return bits;
    }

    private double estimate(List<java.awt.Point> points, int limit, int width, int height) {
        if (points.size() < 80) return 0;
        double best = 0, base = 0, angle = 0;
        int[] bins = new int[2 * (width + height) + 5];
        for (int q = -4 * limit; q <= 4 * limit; q++) {
            double t = Math.toRadians(q / 4.0), sin = Math.sin(t), cos = Math.cos(t);
            Arrays.fill(bins, 0);
            double score = 0;
            for (var p : points) {
                int j = (int) Math.round(p.y * cos - p.x * sin) + width + height;
                score += 2 * bins[j] + 1;
                bins[j]++;
            }
            if (q == 0) base = score;
            if (score > best) {
                best = score;
                angle = q / 4.0;
            }
        }
        return best > base * 1.2 ? angle : 0;
    }

    private void rotate(PDDocument doc, PDPage page, double angle) throws IOException {
        var box = page.getCropBox();
        double x = box.getLowerLeftX() + width(page) / 2,
                y = box.getLowerLeftY() + height(page) / 2;
        double t = Math.toRadians(angle), c = Math.abs(Math.cos(t)), s = Math.abs(Math.sin(t));
        double scale =
                Math.min(
                        width(page) / (width(page) * c + height(page) * s),
                        height(page) / (width(page) * s + height(page) * c));
        var tx = java.awt.geom.AffineTransform.getTranslateInstance(x, y);
        tx.rotate(t);
        tx.scale(scale, scale);
        tx.translate(-x, -y);
        try (var out =
                new PDPageContentStream(doc, page, PDPageContentStream.AppendMode.PREPEND, true)) {
            out.transform(new Matrix(tx));
        }
    }
}
