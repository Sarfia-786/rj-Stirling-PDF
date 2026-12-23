package stirling.software.SPDF.r77stampqr;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.Result;
import com.google.zxing.WriterException;
import com.google.zxing.qrcode.QRCodeWriter;

import stirling.software.SPDF.platform.documents.DocumentTool;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R77StampQrTool implements DocumentTool {
    public String route() {
        return "custom-stamp-qr-seal-library";
    }

    public String table() {
        return "rj_stirling_pdf_stamp_qr_library_f77";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        require(s.text("status").equals("APPROVED"), "Only approved assets can be stamped.");
        String kind = s.text("asset_type");
        String payload =
                s.text("payload_template")
                        .replace("{user}", s.actor())
                        .replace("{date}", s.timestamp().substring(0, 10))
                        .replace("{timestamp}", s.timestamp());
        if (s.flag("include_timestamp") && !payload.contains(s.timestamp()))
            payload += " " + s.timestamp();
        try (var doc = open(one(files))) {
            PDImageXObject qr = null;
            if (kind.equals("QR_CODE")) {
                try {
                    // Keep each QR module as a single bit. PDF readers scale the image at print
                    // DPI.
                    var matrix =
                            new QRCodeWriter()
                                    .encode(
                                            payload,
                                            BarcodeFormat.QR_CODE,
                                            1,
                                            1,
                                            Map.of(
                                                    EncodeHintType.CHARACTER_SET,
                                                    "UTF-8",
                                                    EncodeHintType.MARGIN,
                                                    4));
                    var image =
                            new BufferedImage(
                                    matrix.getWidth(),
                                    matrix.getHeight(),
                                    BufferedImage.TYPE_BYTE_BINARY);
                    for (int y = 0; y < matrix.getHeight(); y++)
                        for (int x = 0; x < matrix.getWidth(); x++)
                            image.setRGB(x, y, matrix.get(x, y) ? 0 : 0xffffff);
                    qr = LosslessFactory.createFromImage(doc, image);
                    qr.setInterpolate(false);
                } catch (WriterException e) {
                    throw new InvalidDocument("The payload exceeds QR capacity.");
                }
            }
            PDImageXObject artwork = null;
            if (payload.startsWith("[png:")) {
                require(
                        !kind.equals("QR_CODE") && payload.startsWith("[png:" + sha(options) + "]"),
                        "Reselect the approved artwork.");
                byte[] bytes = java.util.Base64.getDecoder().decode(options);
                require(
                        bytes.length >= 24
                                && java.nio.ByteBuffer.wrap(bytes).getLong() == 0x89504e470d0a1a0aL
                                && java.nio.ByteBuffer.wrap(bytes, 16, 8).getLong()
                                        == ((192L << 32) | 192L),
                        "Expected normalized PNG artwork.");
                var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                require(
                        image != null && image.getWidth() == 192 && image.getHeight() == 192,
                        "Unreadable artwork.");
                artwork = LosslessFactory.createFromImage(doc, image);
                payload = payload.substring(70);
            } else require(options.isEmpty(), "Save the selected artwork first.");
            var alpha = new PDExtendedGraphicsState();
            alpha.setNonStrokingAlphaConstant(s.number("opacity_percent") / 100f);
            alpha.setStrokingAlphaConstant(s.number("opacity_percent") / 100f);
            int p = 0;
            for (var page : doc.getPages()) {
                float w = width(page), h = height(page);
                boolean watermark = kind.equals("WATERMARK");
                float
                        bw =
                                qr != null
                                        ? Math.min(128, Math.min(w, h) - 24)
                                        : Math.min(w - 24, watermark ? w * 0.8f : 245),
                        bh = qr != null ? bw : 48;
                require(bw >= 72 && bh + 24 <= h, "Page too small for a legible stamp.");
                float x = (w - bw) / 2, y = (h - bh) / 2;
                if (!watermark) {
                    var thumb = render(doc, p, 36);
                    int best = Integer.MAX_VALUE;
                    for (float left : new float[] {w - bw - 12, 12})
                        for (float bottom : new float[] {12, h - bh - 12}) {
                            int ink = 0;
                            for (int i = (int) (left * thumb.getWidth() / w);
                                    i < (left + bw) * thumb.getWidth() / w;
                                    i++)
                                for (int j = (int) ((h - bottom - bh) * thumb.getHeight() / h);
                                        j < (h - bottom) * thumb.getHeight() / h;
                                        j++) if ((thumb.getRGB(i, j) & 0xffffff) != 0xffffff) ink++;
                            if (ink < best) {
                                x = left;
                                y = bottom;
                                best = ink;
                            }
                        }
                }
                try (var out = overlay(doc, page)) {
                    out.setGraphicsStateParameters(alpha);
                    if (qr != null) out.drawImage(qr, x, y, bw, bh);
                    else {
                        out.setNonStrokingColor(0.05f, 0.2f, 0.52f);
                        out.setStrokingColor(0.05f, 0.2f, 0.52f);
                        if (!watermark) {
                            out.addRect(x, y, bw, bh);
                            out.stroke();
                        }
                        if (kind.equals("CORPORATE_SEAL")) {
                            out.addRect(x + 3, y + 3, bw - 6, bh - 6);
                            out.stroke();
                        }
                        float inset = artwork == null ? 8 : 48;
                        if (artwork != null) out.drawImage(artwork, x + 6, y + 6, 36, 36);
                        text(out, s.text("asset_name"), x + inset, y + 28, 14, bw - inset - 8);
                        text(out, payload, x + inset, y + 10, 11, bw - inset - 8);
                    }
                }
                p++;
            }
            return pdf("stamped", doc);
        }
    }
}
