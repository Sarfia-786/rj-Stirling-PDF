package stirling.software.SPDF.platform.documents;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.util.Matrix;

/** Bounded PDF input, display coordinates and reproducible download serialization. */
public final class PdfFiles {
    private PdfFiles() {}

    public static final int MAX_OUTPUT = 64 * 1024 * 1024;

    public static final class InvalidDocument extends IllegalArgumentException {
        public InvalidDocument(String message) {
            super(message);
        }
    }

    public static void require(boolean ok, String message) {
        if (!ok) throw new InvalidDocument(message);
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static String sha(String s) {
        return sha(utf8(s));
    }

    public static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] one(List<byte[]> files) {
        require(files.size() == 1, "Select one PDF.");
        return files.getFirst();
    }

    public static PDDocument open(byte[] bytes) throws IOException {
        return open(bytes, false);
    }

    public static PDDocument open(byte[] bytes, boolean readOnly) throws IOException {
        var d = Loader.loadPDF(bytes);
        try {
            require(!d.isEncrypted(), "Choose an unencrypted PDF.");
            require(
                    readOnly || d.getSignatureDictionaries().isEmpty(),
                    "Signed originals cannot be rewritten.");
            require(
                    d.getNumberOfPages() > 0 && d.getNumberOfPages() <= 1000,
                    "Choose a PDF with 1–1000 pages.");
            for (var page : d.getPages())
                require(
                        width(page) >= 20
                                && height(page) >= 20
                                && width(page) <= 14400
                                && height(page) <= 14400,
                        "Unsupported page dimensions.");
            return d;
        } catch (RuntimeException e) {
            d.close();
            throw e;
        }
    }

    public static BufferedImage render(PDDocument d, int i, int dpi) throws IOException {
        var p = d.getPage(i);
        require(
                dpi > 0 && (double) width(p) * height(p) * dpi * dpi / 5184 <= 16000000,
                "A page exceeds 16 megapixels. Lower the DPI.");
        return new PDFRenderer(d).renderImageWithDPI(i, dpi);
    }

    private static final class LimitedStream extends ByteArrayOutputStream {
        @Override
        public synchronized void write(byte[] b, int off, int len) {
            check(len);
            super.write(b, off, len);
        }

        @Override
        public synchronized void write(int b) {
            check(1);
            super.write(b);
        }

        private void check(int len) {
            require(len <= MAX_OUTPUT - count, "Generated file exceeds 64 MiB.");
        }
    }

    public static byte[] save(PDDocument d) throws IOException {
        var out = new LimitedStream();
        d.setDocumentId(0L);
        d.save(out);
        return out.toByteArray();
    }

    public static DocumentTool.Result pdf(String name, PDDocument d) throws IOException {
        return new DocumentTool.Result(name + ".pdf", save(d));
    }

    public static DocumentTool.Result bundle(String name, Map<String, byte[]> files)
            throws IOException {
        var out = new LimitedStream();
        try (var zip = new ZipOutputStream(out)) {
            for (var item : new TreeMap<>(files).entrySet()) {
                var e = new ZipEntry(item.getKey());
                e.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
                zip.putNextEntry(e);
                zip.write(item.getValue());
                zip.closeEntry();
            }
        }
        return new DocumentTool.Result(name + ".zip", out.toByteArray());
    }

    public static float width(PDPage p) {
        var b = p.getCropBox();
        return p.getRotation() % 180 == 0 ? b.getWidth() : b.getHeight();
    }

    public static float height(PDPage p) {
        var b = p.getCropBox();
        return p.getRotation() % 180 == 0 ? b.getHeight() : b.getWidth();
    }

    /** Origin is the lower left of the displayed crop after rotation. */
    public static Matrix display(PDPage p) {
        var b = p.getCropBox();
        return switch (p.getRotation()) {
            case 90 -> new Matrix(0, 1, -1, 0, b.getUpperRightX(), b.getLowerLeftY());
            case 180 -> new Matrix(-1, 0, 0, -1, b.getUpperRightX(), b.getUpperRightY());
            case 270 -> new Matrix(0, -1, 1, 0, b.getLowerLeftX(), b.getUpperRightY());
            default -> Matrix.getTranslateInstance(b.getLowerLeftX(), b.getLowerLeftY());
        };
    }

    public static PDPageContentStream overlay(PDDocument d, PDPage p) throws IOException {
        var out = new PDPageContentStream(d, p, PDPageContentStream.AppendMode.APPEND, true, true);
        out.transform(display(p));
        return out;
    }

    public static PDFont font() {
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    }

    public static void text(
            PDPageContentStream out, String value, float x, float y, float size, float available)
            throws IOException {
        if (value.isBlank()) return;
        var face = font();
        float fit = Math.min(size, 1000 * available / Math.max(1, face.getStringWidth(value)));
        require(fit >= 4, "Text cannot fit the available space.");
        out.beginText();
        out.setFont(face, fit);
        out.newLineAtOffset(x, y);
        out.showText(value);
        out.endText();
    }
}
