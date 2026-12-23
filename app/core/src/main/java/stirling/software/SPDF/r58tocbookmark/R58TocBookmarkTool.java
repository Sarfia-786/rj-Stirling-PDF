package stirling.software.SPDF.r58tocbookmark;

import static stirling.software.SPDF.platform.documents.PdfFiles.*;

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
import org.apache.pdfbox.text.TextPosition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import stirling.software.SPDF.platform.documents.DocumentTool;
import stirling.software.SPDF.platform.documents.PdfIndex;

@Component
@ConditionalOnProperty(name = "stirling.documents.enabled", havingValue = "true")
public final class R58TocBookmarkTool implements DocumentTool {
    public String route() {
        return "header-footer-toc-auto-bookmark";
    }

    public String table() {
        return "rj_stirling_pdf_toc_bookmarks_f58";
    }

    @Override
    public Result produce(Settings s, List<byte[]> files, String options) throws IOException {

        try (var doc = open(one(files))) {
            String title = s.text("template_name");
            List<PdfIndex.Entry> entries = new ArrayList<>();
            List<String> titles = new ArrayList<>();
            var scanner = new HeadingScanner();
            if (s.flag("auto_detect_headings")) scanner.getText(doc);
            var sizes =
                    scanner.headings.values().stream()
                            .map(Heading::size)
                            .distinct()
                            .sorted(Comparator.reverseOrder())
                            .toList();
            for (int i = 0; i < doc.getNumberOfPages(); i++) {
                var h = scanner.headings.get(i + 1);
                String chapter = h == null ? "Page " + (i + 1) : h.title();
                int level = h == null ? 1 : sizes.indexOf(h.size()) + 1;
                if (level <= s.number("toc_depth"))
                    entries.add(new PdfIndex.Entry(chapter, i, level));
                titles.add(chapter);
            }
            int start = PdfIndex.insert(doc, title, entries);
            for (int i = start; i < doc.getNumberOfPages(); i++) {
                var p = doc.getPage(i);
                try (var out = overlay(doc, p)) {
                    String section = titles.get(i - start);
                    for (String key : List.of("header_pattern", "footer_pattern")) {
                        String line =
                                s.text(key)
                                        .replace("{{page}}", Integer.toString(i + 1))
                                        .replace(
                                                "{{pages}}",
                                                Integer.toString(doc.getNumberOfPages()))
                                        .replace("{{title}}", title)
                                        .replace("{{org}}", s.text("tenant_id"))
                                        .replace("{{chapter}}", section)
                                        .replace("{{section}}", section);
                        text(
                                out,
                                line,
                                14,
                                key.startsWith("header") ? height(p) - 16 : 8,
                                10,
                                width(p) - 28);
                    }
                }
            }
            return pdf("indexed", doc);
        }
    }

    private record Heading(String title, float size) {}

    private static final class HeadingScanner extends PDFTextStripper {
        private final Map<Integer, Heading> headings = new HashMap<>();

        @Override
        protected void writeString(String text, List<TextPosition> positions) {
            if (text.isBlank()) return;
            float size =
                    (float)
                            positions.stream()
                                    .mapToDouble(TextPosition::getFontSizeInPt)
                                    .max()
                                    .orElse(0);
            String line = text.strip();
            Heading candidate = new Heading(line.substring(0, Math.min(110, line.length())), size);
            headings.merge(getCurrentPageNo(), candidate, (a, b) -> a.size() >= b.size() ? a : b);
        }
    }
}
