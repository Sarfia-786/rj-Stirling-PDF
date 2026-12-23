package stirling.software.SPDF.r42bates;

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
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R42BatesTool implements DocumentTool {
    public String route() {
        return "legal-bates-stamping-slip-sheets";
    }

    public String table() {
        return "rj_stirling_pdf_bates_jobs_f42";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        var index = new StringBuilder("source,source_page,output_page,bates,source_sha256\n");
        try (var output = new PDDocument()) {
            int count = 0;
            for (int i = 0; i < files.size(); i++) {
                var raw = files.get(i);
                var hash = sha(raw);
                try (var source = open(raw)) {
                    require(
                            count + source.getNumberOfPages() <= s.number("page_count"),
                            "More pages than the assigned range.");
                    if (s.flag("include_slip_sheets")) {
                        var slip = new PDPage(PDRectangle.LETTER);
                        output.addPage(slip);
                        try (var out = overlay(output, slip)) {
                            text(out, "Exhibit " + (i + 1), 56, 620, 30, 490);
                            text(out, s.text("matter_code"), 56, 570, 16, 490);
                            text(
                                    out,
                                    label(s, count)
                                            + " to "
                                            + label(s, count + source.getNumberOfPages() - 1),
                                    56,
                                    525,
                                    14,
                                    490);
                        }
                        index.append(i + 1)
                                .append(",0,")
                                .append(output.getNumberOfPages())
                                .append(",,")
                                .append(hash)
                                .append('\n');
                    }
                    for (int p = 0; p < source.getNumberOfPages(); p++) {
                        var original = source.getPage(p);
                        var page = output.importPage(original);
                        page.setResources(original.getResources());
                        String label = label(s, count++);
                        require(
                                !original.getCOSObject().containsKey("RJBates"),
                                "A page is already numbered.");
                        float[] box =
                                corner(
                                        render(source, p, 36),
                                        s.text("stamp_position"),
                                        width(page),
                                        height(page),
                                        label);
                        try (var out = overlay(output, page)) {
                            text(out, label, box[0], box[1], box[2], width(page) - box[0]);
                        }
                        page.getCOSObject().setString("RJBates", label);
                        index.append(i + 1)
                                .append(',')
                                .append(p + 1)
                                .append(',')
                                .append(output.getNumberOfPages())
                                .append(',')
                                .append(label)
                                .append(',')
                                .append(hash)
                                .append('\n');
                    }
                }
            }
            require(
                    count == s.number("page_count")
                            && label(s, count - 1).equals(s.text("end_bates_label")),
                    "Page count does not match the assigned Bates range.");
            return bundle(
                    "exhibits",
                    Map.of("exhibits.pdf", save(output), "index.csv", utf8(index.toString())));
        }
    }

    private String label(Settings s, int offset) {
        return String.format(
                Locale.ROOT,
                "%s-%0" + s.number("zero_pad_width") + "d",
                s.text("bates_prefix"),
                Math.addExact(s.integer("start_number"), offset));
    }

    private float[] corner(BufferedImage image, String position, float w, float h, String label)
            throws IOException {
        for (int size : new int[] {11, 9, 7}) {
            float length = font().getStringWidth(label) * size / 1000;
            if (length + 22 > w || h < 40) continue;
            for (int shift = 0; shift < 4; shift++) {
                float x = position.endsWith("RIGHT") ? w - 10 - length : 10,
                        y = position.startsWith("TOP") ? h - 10 - size : 10;
                x += (position.endsWith("RIGHT") ? -1 : 1) * shift * (w - length - 20) / 3;
                boolean clear = true;
                for (int row = (int) ((h - y - size - 3) * image.getHeight() / h);
                        row < (h - y + 3) * image.getHeight() / h && clear;
                        row++)
                    for (int col = (int) ((x - 2) * image.getWidth() / w);
                            col < (x + length + 2) * image.getWidth() / w;
                            col++) {
                        var c = new java.awt.Color(image.getRGB(col, row));
                        if (Math.min(c.getRed(), Math.min(c.getGreen(), c.getBlue())) < 240) {
                            clear = false;
                            break;
                        }
                    }
                if (clear) return new float[] {x, y, size};
            }
        }
        throw new InvalidDocument("Stamp would overlap content. Choose another margin.");
    }
}
