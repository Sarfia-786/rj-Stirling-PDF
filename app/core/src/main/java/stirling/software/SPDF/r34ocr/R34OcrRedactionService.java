package stirling.software.SPDF.r34ocr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrAuditTransition;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactRequest;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrRedactionRecord;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.OcrTenantUsage;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.PiiRedactionFinding;
import stirling.software.SPDF.r34ocr.R34OcrRedactionModels.SealRedactionRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class R34OcrRedactionService {

    public static final String EVENT_TYPE =
            "com.signet.r43.r34_neural_ocr_permanent_pii_redaction.v1";
    private static final String GENESIS_HASH = "0".repeat(64);
    private static final String HMAC_ALG = "HmacSHA256";
    private static final Set<String> ALLOWED_SEAL_STATES =
            Set.of("VERIFIED_REDACTED", "ARCHIVED", "QUARANTINED");

    private static final Map<String, Pattern> PII_PATTERNS = buildPatterns();

    private final R34OcrRedactionRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, CachedRedaction> deterministicCache =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UsageCounters> usageByTenant =
            new ConcurrentHashMap<>();

    private record CachedRedaction(
            int pagesProcessed,
            String redactedText,
            List<PiiRedactionFinding> findings,
            byte[] scrubbedPdfBytes) {}

    private static final class UsageCounters {
        final AtomicLong jobs = new AtomicLong();
        final AtomicLong pages = new AtomicLong();
        final AtomicLong pii = new AtomicLong();
        final AtomicLong cacheHits = new AtomicLong();
    }

    @Autowired
    public R34OcrRedactionService(
            R34OcrRedactionRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r43.f02.hmac-secret:}") String configuredSecret) {
        this(repository, objectMapper, deriveKey(configuredSecret));
    }

    public R34OcrRedactionService(
            R34OcrRedactionRepository repository, ObjectMapper objectMapper, byte[] hmacKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
    }

    public boolean isTenantDegraded(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId);
    }

    public void setTenantDegradedMode(String tenantId, boolean enabled) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
    }

    public OcrRedactionRecord redact(
            String tenantId, String idempotencyKey, OcrRedactRequest request) {
        long startNanos = System.nanoTime();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (request == null
                || ((request.pdfBase64() == null || request.pdfBase64().isBlank())
                        && (request.rawTextFallback() == null
                                || request.rawTextFallback().isBlank()))) {
            throw new IllegalArgumentException("Either pdfBase64 or rawTextFallback is required");
        }
        int chunkLimit = request.maxPagesPerChunk() <= 0 ? 16 : request.maxPagesPerChunk();
        if (chunkLimit > 256) {
            throw new IllegalArgumentException("maxPagesPerChunk exceeds backpressure limit (256)");
        }

        Set<String> activeCategories = resolveCategories(request.categories());
        String payloadSha256 = sha256Hex(canonicalPayload(request, activeCategories));

        Optional<OcrRedactionRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey);
        if (existing.isPresent()) {
            OcrRedactionRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new R34OcrRedactionRepository.ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
            return prev;
        }

        boolean degraded = isTenantDegraded(tenantId);
        String cacheKey = tenantId + "::" + payloadSha256 + "::" + degraded;
        CachedRedaction cached = deterministicCache.get(cacheKey);
        boolean cacheHit = cached != null;

        CachedRedaction outcome;
        if (cacheHit) {
            outcome = cached;
        } else {
            outcome = executeOcrAndScrub(request, activeCategories, degraded);
            deterministicCache.put(cacheKey, outcome);
        }

        String redactedTextSha256 = sha256Hex(outcome.redactedText());
        String outputHmac = hmacSha256Hex(tenantId + "|" + redactedTextSha256);
        String recordId = "r43f02_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();

        String h1 = chainChecksum(GENESIS_HASH, recordId, tenantId, 1, "EXTRACTED", payloadSha256);
        OcrAuditTransition t1 =
                new OcrAuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        1,
                        "EXTRACTED",
                        GENESIS_HASH,
                        h1,
                        EVENT_TYPE,
                        now);

        String finalState = degraded ? "REDACTED_DEGRADED" : "REDACTED_PERMANENT";
        String h2 = chainChecksum(h1, recordId, tenantId, 2, finalState, redactedTextSha256);
        OcrAuditTransition t2 =
                new OcrAuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        2,
                        finalState,
                        h1,
                        h2,
                        EVENT_TYPE,
                        now);

        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        String preview =
                outcome.redactedText().length() > 512
                        ? outcome.redactedText().substring(0, 512)
                        : outcome.redactedText();

        OcrRedactionRecord candidate =
                new OcrRedactionRecord(
                        recordId,
                        tenantId,
                        idempotencyKey.trim(),
                        payloadSha256,
                        finalState,
                        1L,
                        outcome.pagesProcessed(),
                        outcome.findings().size(),
                        preview,
                        redactedTextSha256,
                        outputHmac,
                        h2,
                        cacheHit,
                        degraded,
                        latencyMs,
                        List.copyOf(outcome.findings()),
                        now,
                        now,
                        List.of(t1, t2));

        OcrRedactionRecord saved =
                repository.insertIdempotent(candidate, outcome.scrubbedPdfBytes());
        if (saved.id().equals(recordId)) {
            UsageCounters counters =
                    usageByTenant.computeIfAbsent(tenantId, k -> new UsageCounters());
            counters.jobs.incrementAndGet();
            counters.pages.addAndGet(outcome.pagesProcessed());
            counters.pii.addAndGet(outcome.findings().size());
            if (cacheHit) {
                counters.cacheHits.incrementAndGet();
            }
        }
        return saved;
    }

    public Optional<OcrRedactionRecord> getRecord(String tenantId, String id) {
        return repository.findByTenantAndId(tenantId, id);
    }

    public Optional<byte[]> getScrubbedPdf(String tenantId, String id) {
        return repository.findScrubbedPdf(tenantId, id);
    }

    public Optional<OcrRedactionRecord> sealRecord(
            String tenantId, String id, SealRedactionRequest req) {
        if (req == null
                || req.targetState() == null
                || !ALLOWED_SEAL_STATES.contains(req.targetState())) {
            throw new IllegalArgumentException("targetState must be one of " + ALLOWED_SEAL_STATES);
        }
        Optional<OcrRedactionRecord> existingOpt = repository.findByTenantAndId(tenantId, id);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        OcrRedactionRecord current = existingOpt.get();
        int nextSeq = current.auditTrail().size() + 1;
        Instant now = Instant.now();
        String nextHash =
                chainChecksum(
                        current.auditChecksum(),
                        id,
                        tenantId,
                        nextSeq,
                        req.targetState(),
                        req.reason() == null ? "" : req.reason());
        OcrAuditTransition transition =
                new OcrAuditTransition(
                        UUID.randomUUID().toString(),
                        id,
                        tenantId,
                        nextSeq,
                        req.targetState(),
                        current.auditChecksum(),
                        nextHash,
                        EVENT_TYPE,
                        now);
        return repository.updateWithOptimisticLock(
                tenantId, id, req.expectedVersion(), req.targetState(), nextHash, transition, now);
    }

    public boolean deleteRecord(String tenantId, String id) {
        return repository.deleteCascade(tenantId, id);
    }

    public OcrTenantUsage getUsage(String tenantId) {
        UsageCounters c = usageByTenant.get(tenantId);
        return new OcrTenantUsage(
                tenantId,
                c == null ? 0L : c.jobs.get(),
                c == null ? 0L : c.pages.get(),
                c == null ? 0L : c.pii.get(),
                c == null ? 0L : c.cacheHits.get(),
                isTenantDegraded(tenantId));
    }

    public boolean verifyOutputHmac(String tenantId, String redactedSha256, String candidateHmac) {
        if (tenantId == null || redactedSha256 == null || candidateHmac == null) {
            return false;
        }
        String expected = hmacSha256Hex(tenantId + "|" + redactedSha256);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                candidateHmac.getBytes(StandardCharsets.UTF_8));
    }

    private CachedRedaction executeOcrAndScrub(
            OcrRedactRequest request, Set<String> categories, boolean degraded) {
        List<String> pageTexts = new ArrayList<>();
        if (request.pdfBase64() != null && !request.pdfBase64().isBlank()) {
            byte[] pdfBytes;
            try {
                pdfBytes = Base64.getDecoder().decode(request.pdfBase64().trim());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid base64 PDF input", ex);
            }
            try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
                PDFTextStripper stripper = new PDFTextStripper();
                int pages = doc.getNumberOfPages();
                if (pages == 0) {
                    throw new IllegalArgumentException("PDF must contain at least one page");
                }
                for (int p = 1; p <= pages; p++) {
                    stripper.setStartPage(p);
                    stripper.setEndPage(p);
                    String text = stripper.getText(doc);
                    if (text.isBlank()) {
                        throw new IllegalArgumentException(
                                "No extractable text on PDF page " + p + "; OCR is required");
                    }
                    pageTexts.add(text);
                }
            } catch (IOException ex) {
                throw new IllegalArgumentException("Corrupt or unreadable PDF payload", ex);
            }
        } else {
            pageTexts.add(request.rawTextFallback());
        }

        List<PiiRedactionFinding> findings = new ArrayList<>();
        List<String> scrubbedPages = new ArrayList<>(pageTexts.size());
        StringBuilder fullRedacted = new StringBuilder();

        for (int idx = 0; idx < pageTexts.size(); idx++) {
            int pageNum = idx + 1;
            String text = pageTexts.get(idx) == null ? "" : pageTexts.get(idx);
            String scrubbed = scrubText(text, pageNum, categories, findings);
            scrubbedPages.add(scrubbed);
            if (idx > 0) {
                fullRedacted.append("\n---PAGE---\n");
            }
            fullRedacted.append(scrubbed);
        }

        byte[] scrubbedPdf =
                (!degraded && request.permanentStreamScrub())
                        ? renderScrubbedPdf(scrubbedPages)
                        : null;

        return new CachedRedaction(
                pageTexts.size(), fullRedacted.toString(), findings, scrubbedPdf);
    }

    private static String scrubText(
            String text,
            int pageNumber,
            Set<String> categories,
            List<PiiRedactionFinding> findings) {
        String current = text;
        for (String category : categories) {
            Pattern pattern = PII_PATTERNS.get(category);
            if (pattern == null) {
                continue;
            }
            Matcher matcher = pattern.matcher(current);
            StringBuilder sb = new StringBuilder();
            String token = "[REDACTED:" + category + "]";
            while (matcher.find()) {
                findings.add(
                        new PiiRedactionFinding(
                                category, pageNumber, matcher.start(), matcher.end(), token));
                matcher.appendReplacement(sb, Matcher.quoteReplacement(token));
            }
            matcher.appendTail(sb);
            current = sb.toString();
        }
        return current;
    }

    private static byte[] renderScrubbedPdf(List<String> scrubbedPages) {
        try (PDDocument out = new PDDocument();
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String pageText : scrubbedPages) {
                PDPage page = new PDPage();
                out.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(out, page)) {
                    cs.beginText();
                    cs.setFont(font, 10);
                    cs.newLineAtOffset(48, 720);
                    String safe =
                            pageText.replaceAll("[\\r\\n]+", " ").replaceAll("[^\\x20-\\x7E]", "?");
                    int maxLen = Math.min(safe.length(), 2000);
                    for (int pos = 0; pos < maxLen; pos += 90) {
                        cs.showText(safe.substring(pos, Math.min(pos + 90, maxLen)));
                        cs.newLineAtOffset(0, -14);
                    }
                    cs.endText();
                }
            }
            out.save(baos);
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to build permanently scrubbed PDF", ex);
        }
    }

    private static Set<String> resolveCategories(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return PII_PATTERNS.keySet();
        }
        Set<String> resolved = new LinkedHashSet<>();
        for (String cat : requested) {
            if (cat == null || !PII_PATTERNS.containsKey(cat.trim().toUpperCase())) {
                throw new IllegalArgumentException("Unsupported PII category: " + cat);
            }
            resolved.add(cat.trim().toUpperCase());
        }
        return resolved;
    }

    private String canonicalPayload(OcrRedactRequest req, Set<String> categories) {
        Map<String, Object> m = new TreeMap<>();
        m.put("pdfBase64", req.pdfBase64() == null ? "" : req.pdfBase64());
        m.put("rawTextFallback", req.rawTextFallback() == null ? "" : req.rawTextFallback());
        m.put("categories", List.copyOf(categories));
        m.put("permanentStreamScrub", req.permanentStreamScrub());
        m.put("maxPagesPerChunk", req.maxPagesPerChunk());
        try {
            return objectMapper.writeValueAsString(m);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to canonicalize R43-F02 payload", ex);
        }
    }

    private static String chainChecksum(
            String prev, String recordId, String tenantId, int seq, String state, String detail) {
        return sha256Hex(
                prev + "|" + recordId + "|" + tenantId + "|" + seq + "|" + state + "|" + detail);
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            return toHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String sha256Hex(String input) {
        try {
            return toHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] deriveKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    private static Map<String, Pattern> buildPatterns() {
        Map<String, Pattern> map = new LinkedHashMap<>();
        map.put("SSN", Pattern.compile("\\b\\d{3}-\\d{2}-\\d{4}\\b"));
        map.put("EMAIL", Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b"));
        map.put("CARD", Pattern.compile("\\b(?:\\d{4}[- ]?){3}\\d{4}\\b"));
        map.put(
                "PHONE",
                Pattern.compile("\\b(?:\\+?1[- .]?)?\\(?\\d{3}\\)?[- .]\\d{3}[- .]\\d{4}\\b"));
        return Map.copyOf(map);
    }
}
