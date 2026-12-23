package stirling.software.SPDF.r54preflight;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.awt.color.ColorSpace;
import java.awt.color.ICC_Profile;
import java.awt.image.BufferedImage;
import java.awt.image.ColorConvertOp;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceCMYK;
import org.apache.pdfbox.pdmodel.graphics.color.PDOutputIntent;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R54PreflightTool implements DocumentTool {
    public String route() {
        return "booklet-n-up-crop-print-preflight";
    }

    public String table() {
        return "rj_stirling_pdf_print_preflights_f54";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        String layout = s.text("imposition_mode"), color = s.text("color_space");
        boolean cmyk = color.startsWith("CMYK"),
                gray = color.equals("GRAYSCALE"),
                book = layout.equals("BOOKLET_SADDLE");
        int cols = layout.equals("CROP_BLEED") ? 1 : 2, rows = layout.equals("NUP_2X2") ? 2 : 1;
        int dpi = s.number("min_image_dpi");
        float bleed = s.number("bleed_mm") * 72 / 25.4f;
        try (var source = open(one(files));
                var doc = new PDDocument()) {
            ICC_Profile profile =
                    cmyk
                            ? pressProfile()
                            : ICC_Profile.getInstance(
                                    gray ? ColorSpace.CS_GRAY : ColorSpace.CS_sRGB);
            var intent = new PDOutputIntent(doc, new ByteArrayInputStream(profile.getData()));
            intent.setOutputConditionIdentifier(cmyk ? "Custom CMYK" : gray ? "Gray" : "sRGB");
            intent.setInfo(intent.getOutputConditionIdentifier());
            if (cmyk) {
                intent.getCOSObject().setName(COSName.S, "GTS_PDFX");
                doc.getDocumentInformation()
                        .setCustomMetadataValue(
                                "RequestedPrintStandard",
                                color.endsWith("X4") ? "PDF/X-4" : "PDF/X-1a:2001");
                doc.getDocumentInformation().setTrapped("False");
                doc.getDocumentInformation().setTitle(s.text("job_name"));
            }
            doc.getDocumentCatalog().addOutputIntent(intent);
            int total = source.getNumberOfPages(), padded = book ? ((total + 3) / 4) * 4 : total;
            float cw = width(source.getPage(0)), ch = height(source.getPage(0));
            float gap = 2 * bleed + 24,
                    w = cols * cw + (cols - 1) * gap,
                    h = rows * ch + (rows - 1) * gap,
                    margin = bleed + 14;
            require(
                    w + 2 * margin <= 14400 && h + 2 * margin <= 14400,
                    "Sheet dimensions exceed the PDF page limit.");
            for (int start = 0; start < padded; start += cols * rows) {
                var page = new PDPage(new PDRectangle(w + 2 * margin, h + 2 * margin));
                doc.addPage(page);
                page.setTrimBox(new PDRectangle(margin, margin, w, h));
                page.setBleedBox(new PDRectangle(14, 14, w + 2 * bleed, h + 2 * bleed));
                try (var out = overlay(doc, page)) {
                    for (int slot = 0; slot < cols * rows; slot++) {
                        int i = start + slot;
                        if (book) {
                            int low = start / 2;
                            i = (slot == 0) == (low % 2 == 0) ? padded - low - 1 : low;
                        }
                        if (i >= total) continue;
                        float x = margin + (slot % cols) * (cw + gap),
                                y = margin + (rows - 1 - slot / cols) * (ch + gap);
                        var img = render(source, i, dpi);
                        float scale = Math.min(cw / img.getWidth(), ch / img.getHeight());
                        float iw = img.getWidth() * scale, ih = img.getHeight() * scale;
                        PDImageXObject raster;
                        if (cmyk) raster = separate(doc, img, profile);
                        else if (gray) {
                            var g =
                                    new BufferedImage(
                                            img.getWidth(),
                                            img.getHeight(),
                                            BufferedImage.TYPE_BYTE_GRAY);
                            new ColorConvertOp(null).filter(img, g);
                            raster = LosslessFactory.createFromImage(doc, g);
                        } else raster = LosslessFactory.createFromImage(doc, img);
                        out.drawImage(raster, x + (cw - iw) / 2, y + (ch - ih) / 2, iw, ih);
                        out.setLineWidth(0.35f);
                        if (cmyk) out.setStrokingColor(0f, 0f, 0f, 1f);
                        for (int a : new int[] {-1, 1})
                            for (int b : new int[] {-1, 1}) {
                                float u = x + (a == 1 ? cw : 0), v = y + (b == 1 ? ch : 0);
                                out.moveTo(u + a * (bleed + 2), v);
                                out.lineTo(u + a * (bleed + 10), v);
                                out.moveTo(u, v + b * (bleed + 2));
                                out.lineTo(u, v + b * (bleed + 10));
                                out.stroke();
                            }
                    }
                }
            }
            return pdf("print", doc);
        }
    }

    private final String profilePath;

    public R54PreflightTool(
            @org.springframework.beans.factory.annotation.Value(
                            "${stirling.documents.cmyk-profile:/usr/share/color/icc/ghostscript/default_cmyk.icc}")
                    String profilePath) {
        this.profilePath = profilePath;
    }

    private ICC_Profile pressProfile() throws IOException {
        var file = java.nio.file.Path.of(profilePath);
        require(java.nio.file.Files.isRegularFile(file), "Configure the press output ICC profile.");
        try (var in = java.nio.file.Files.newInputStream(file)) {
            var profile = ICC_Profile.getInstance(in);
            require(
                    profile.getColorSpaceType() == ColorSpace.TYPE_CMYK
                            && profile.getData(ICC_Profile.icSigBToA0Tag) != null,
                    "A CMYK output profile with B2A conversion is required.");
            return profile;
        }
    }

    private PDImageXObject separate(PDDocument doc, BufferedImage img, ICC_Profile profile)
            throws IOException {
        var op =
                new ColorConvertOp(
                        new ICC_Profile[] {ICC_Profile.getInstance(ColorSpace.CS_sRGB), profile},
                        null);
        int w = img.getWidth(), h = img.getHeight();
        var input = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        var g = input.createGraphics();
        try {
            g.drawImage(img, 0, 0, null);
        } finally {
            g.dispose();
        }
        var result = op.filter(input.getRaster(), null);
        byte[] data = (byte[]) result.getDataElements(0, 0, w, h, null);
        for (int i = 0; i < w * h; i++)
            if ((img.getRGB(i % w, i / w) & 0xffffff) == 0) {
                Arrays.fill(data, i * 4, i * 4 + 3, (byte) 0);
                data[i * 4 + 3] = (byte) 255;
            }
        var buffer = new ByteArrayOutputStream();
        try (var zip = new java.util.zip.DeflaterOutputStream(buffer)) {
            zip.write(data);
        }
        return new PDImageXObject(
                doc,
                new ByteArrayInputStream(buffer.toByteArray()),
                COSName.FLATE_DECODE,
                w,
                h,
                8,
                PDDeviceCMYK.INSTANCE);
    }
}
