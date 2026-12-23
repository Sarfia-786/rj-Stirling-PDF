package stirling.software.SPDF.r57xrefrepair;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

import org.apache.pdfbox.cos.*;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;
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
public final class R57XrefRepairTool implements DocumentTool {
    public String route() {
        return "corrupt-truncated-pdf-xref-repair";
    }

    public String table() {
        return "rj_stirling_pdf_xref_repairs_f57";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        var raw = one(files);
        require(
                sha(raw).equalsIgnoreCase(s.text("source_doc_sha256")),
                "The source digest does not match.");
        String mode = s.text("repair_mode");
        boolean salvage = mode.equals("TRUNCATION_SALVAGE") || mode.equals("DEEP_HEURISTIC");
        require(
                new String(raw, 0, Math.min(raw.length, 1024), StandardCharsets.ISO_8859_1)
                        .contains("%PDF-"),
                "PDF header missing.");
        try (var doc = open(raw)) {
            List<Integer> lost = new ArrayList<>();
            int original = doc.getNumberOfPages();
            for (int i = original - 1; i >= 0; i--) {
                try {
                    var p = doc.getPage(i);
                    if (p.hasContents())
                        try (var stream = p.getContents()) {
                            require(stream.readNBytes(1).length == 1, "Empty page stream.");
                            if (!mode.equals("XREF_REBUILD"))
                                stream.transferTo(OutputStream.nullOutputStream());
                        }
                    render(doc, i, 36);
                } catch (IOException | IllegalArgumentException e) {
                    if (!salvage)
                        throw new InvalidDocument(
                                "A page could not be read. Select salvage to recover intact pages.");
                    doc.removePage(i);
                    lost.add(i + 1);
                }
            }
            require(doc.getNumberOfPages() > 0, "No intact pages recovered.");
            byte[] fixed = save(doc);
            if (s.flag("linearize_output")) fixed = linearize(fixed);
            try (var source = new RandomAccessReadBuffer(fixed);
                    var checked = new PDFParser(source).parse(false)) {
                require(
                        checked.getNumberOfPages() == original - lost.size(),
                        "Rebuilt page tree is inconsistent.");
                for (int i = 0; i < checked.getNumberOfPages(); i++) render(checked, i, 36);
            }
            Collections.reverse(lost);
            return bundle(
                    "recovery",
                    Map.of(
                            "repaired.pdf",
                            fixed,
                            "recovery.txt",
                            utf8(
                                    "Mode "
                                            + mode
                                            + "\nOriginal pages "
                                            + original
                                            + "\nRecovered pages "
                                            + doc.getNumberOfPages()
                                            + "\nOmitted original pages "
                                            + lost
                                            + "\nSource SHA-256 "
                                            + sha(raw)
                                            + "\nResult SHA-256 "
                                            + sha(fixed)
                                            + "\n")));
        }
    }

    private byte[] linearize(byte[] bytes) throws IOException {
        var directory = Files.createTempDirectory("stirling-repair-");
        var source = directory.resolve("input.pdf");
        var output = directory.resolve("output.pdf");
        try {
            Files.write(source, bytes);
            var process =
                    new ProcessBuilder(
                                    "qpdf",
                                    "--linearize",
                                    "--deterministic-id",
                                    source.toString(),
                                    output.toString())
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
            try {
                require(
                        process.waitFor(45, java.util.concurrent.TimeUnit.SECONDS)
                                && process.exitValue() == 0,
                        "Linearization failed.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during linearization.", e);
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            require(Files.size(output) <= MAX_OUTPUT, "Linearized file exceeds 64 MiB.");
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(source);
            Files.deleteIfExists(output);
            Files.deleteIfExists(directory);
        }
    }
}
