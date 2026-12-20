package stirling.software.SPDF.pdfa3;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentCatalog;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.graphics.color.PDOutputIntent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ComplianceFinding;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ConflictException;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.NotFoundException;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.TenantUsageSnapshot;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidatePdfA3Request;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationAuditEntry;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.ValidationRecord;
import stirling.software.SPDF.pdfa3.PdfA3ValidatorModels.WebhookConfig;
import stirling.software.SPDF.platform.auth.PlatformAuthException;
import stirling.software.SPDF.platform.auth.PlatformAuthGuard;
import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core service for Feature R43-F04 (PDF/A-3 Archival & Compliance Validator).
 *
 * <p>Performs hybrid PDFBox 3.0.8 structural and ISO 19005-3 compliance checks with source-span
 * grounding, confidence calibration, SHA-256 audit chaining, HMAC-SHA256 webhook signing, SSRF
 * egress protection, and per-tenant degraded-mode fallback.
 */
@Service
public class PdfA3ValidatorService {

    public static final String EVENT_TYPE =
            "com.signet.r43.pdf_a_3_archival_compliance_validator.v1";
    public static final String STATE_VALIDATED = "VALIDATED";
    public static final String STATE_ACKNOWLEDGED = "ACKNOWLEDGED";
    public static final String GENESIS_CHECKSUM = "0".repeat(64);

    private static final String HMAC_ALG = "HmacSHA256";
    private static final int MAX_PAYLOAD_BYTES = 50 * 1024 * 1024;
    private static final Set<String> ALLOWED_CONFORMANCE_LEVELS =
            Set.of("PDF/A-3A", "PDF/A-3B", "PDF/A-3U");
    private static final Set<String> VALID_AF_RELATIONSHIPS =
            Set.of("Source", "Data", "Alternative", "Supplement", "Unspecified");

    private final PdfA3ValidatorRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, TenantCounters> usageByTenant =
            new ConcurrentHashMap<>();

    private static final class TenantCounters {
        final AtomicLong totalValidations = new AtomicLong();
        final AtomicLong compliantCount = new AtomicLong();
        final AtomicLong nonCompliantCount = new AtomicLong();
        final AtomicLong degradedCount = new AtomicLong();
        final AtomicLong acknowledgedCount = new AtomicLong();
        final AtomicLong deletedCount = new AtomicLong();
        final AtomicLong totalBytesProcessed = new AtomicLong();
    }

    @Autowired
    public PdfA3ValidatorService(PdfA3ValidatorRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, Clock.systemUTC());
    }

    public PdfA3ValidatorService(
            PdfA3ValidatorRepository repository, ObjectMapper objectMapper, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ValidationRecord validate(
            PlatformAuthPrincipal principal, ValidatePdfA3Request request) {
        if (request == null) {
            throw new IllegalArgumentException("Validation request body is required");
        }
        String idempotencyKey =
                request.idempotencyKey() == null ? "" : request.idempotencyKey().trim();
        if (idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException(
                    "idempotencyKey is required and must be 1..128 characters");
        }

        String conformanceLevel = normalizeConformanceLevel(request.conformanceLevel());
        byte[] pdfBytes = decodePdfPayload(request.pdfBase64());
        if (request.webhook() != null) {
            validateWebhookConfig(request.webhook());
        }

        String tenantId = principal.tenantId();
        String payloadSha256 = sha256Hex(pdfBytes);

        Optional<ValidationRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey);
        if (existingOpt.isPresent()) {
            ValidationRecord existing = existingOpt.get();
            if (existing.payloadSha256().equals(payloadSha256)
                    && existing.conformanceLevel().equals(conformanceLevel)) {
                return existing;
            }
            throw new ConflictException(
                    "IDEMPOTENCY_PAYLOAD_MISMATCH",
                    "Idempotency key already bound to a different payload or conformance level");
        }

        long startNanos = System.nanoTime();
        boolean degraded = degradedTenants.contains(tenantId);
        EvaluationOutcome outcome =
                degraded
                        ? evaluateDegradedFallback(pdfBytes, conformanceLevel)
                        : evaluateFullPdfBox(pdfBytes, conformanceLevel);
        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);

        Instant now = clock.instant();
        String validationId = "pdfa3_" + UUID.randomUUID().toString().replace("-", "");
        String auditChecksum =
                computeAuditChecksum(
                        GENESIS_CHECKSUM,
                        validationId,
                        tenantId,
                        1L,
                        EVENT_TYPE,
                        payloadSha256,
                        STATE_VALIDATED);

        String webhookSignature = null;
        if (request.webhook() != null) {
            String canonicalEvent =
                    buildCanonicalWebhookPayload(
                            validationId,
                            tenantId,
                            payloadSha256,
                            conformanceLevel,
                            outcome.compliant(),
                            outcome.confidenceScore(),
                            auditChecksum);
            webhookSignature = computeHmacSha256Hex(request.webhook().secret(), canonicalEvent);
        }

        ValidationRecord record =
                new ValidationRecord(
                        validationId,
                        tenantId,
                        idempotencyKey,
                        payloadSha256,
                        STATE_VALIDATED,
                        1L,
                        conformanceLevel,
                        outcome.compliant(),
                        outcome.confidenceScore(),
                        outcome.findings(),
                        auditChecksum,
                        degraded,
                        latencyMs,
                        now,
                        now,
                        webhookSignature,
                        EVENT_TYPE);

        Map<String, Object> auditDetails = new LinkedHashMap<>();
        auditDetails.put("conformanceLevel", conformanceLevel);
        auditDetails.put("compliant", outcome.compliant());
        auditDetails.put("confidenceScore", outcome.confidenceScore());
        auditDetails.put("findingCount", outcome.findings().size());
        auditDetails.put("degradedFallbackUsed", degraded);
        auditDetails.put("latencyMs", latencyMs);
        auditDetails.put("payloadSha256", payloadSha256);

        ValidationAuditEntry auditEntry =
                new ValidationAuditEntry(
                        "aud_" + UUID.randomUUID().toString().replace("-", ""),
                        validationId,
                        tenantId,
                        1L,
                        EVENT_TYPE,
                        principal.principalId(),
                        GENESIS_CHECKSUM,
                        auditChecksum,
                        toJson(auditDetails),
                        now);

        ValidationRecord persisted = repository.insertWithAudit(record, auditEntry);
        recordValidationUsage(tenantId, outcome.compliant(), degraded, pdfBytes.length);
        return persisted;
    }

    public ValidationRecord getValidation(PlatformAuthPrincipal principal, String id) {
        enforceTenantOwnership(principal, id);
        return repository
                .findByIdAndTenant(id, principal.tenantId())
                .orElseThrow(
                        () ->
                                new NotFoundException(
                                        "VALIDATION_NOT_FOUND",
                                        "Validation record not found: " + id));
    }

    public List<ValidationAuditEntry> getAuditTrail(PlatformAuthPrincipal principal, String id) {
        enforceTenantOwnership(principal, id);
        return repository.findAuditEntries(id, principal.tenantId());
    }

    public ValidationRecord acknowledge(
            PlatformAuthPrincipal principal, String id, long expectedVersion, String note) {
        enforceTenantOwnership(principal, id);
        ValidationRecord current =
                repository
                        .findByIdAndTenant(id, principal.tenantId())
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "VALIDATION_NOT_FOUND",
                                                "Validation record not found: " + id));

        if (current.version() != expectedVersion) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version "
                            + expectedVersion
                            + "; current version is "
                            + current.version());
        }

        List<ValidationAuditEntry> existingAudits =
                repository.findAuditEntries(id, principal.tenantId());
        long nextSeq = existingAudits.size() + 1L;
        Instant now = clock.instant();
        String newChecksum =
                computeAuditChecksum(
                        current.auditChecksum(),
                        id,
                        principal.tenantId(),
                        nextSeq,
                        EVENT_TYPE,
                        current.payloadSha256(),
                        STATE_ACKNOWLEDGED);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("action", "ACKNOWLEDGE");
        details.put("expectedVersion", expectedVersion);
        details.put("newVersion", expectedVersion + 1L);
        if (note != null && !note.isBlank()) {
            details.put("note", note.trim());
        }

        ValidationAuditEntry auditEntry =
                new ValidationAuditEntry(
                        "aud_" + UUID.randomUUID().toString().replace("-", ""),
                        id,
                        principal.tenantId(),
                        nextSeq,
                        EVENT_TYPE,
                        principal.principalId(),
                        current.auditChecksum(),
                        newChecksum,
                        toJson(details),
                        now);

        ValidationRecord updated =
                repository
                        .updateStateOptimistic(
                                id,
                                principal.tenantId(),
                                expectedVersion,
                                STATE_ACKNOWLEDGED,
                                newChecksum,
                                now,
                                auditEntry)
                        .orElseThrow(
                                () ->
                                        new ConflictException(
                                                "OPTIMISTIC_LOCK_CONFLICT",
                                                "Concurrent modification detected for validation "
                                                        + id));

        usageByTenant
                .computeIfAbsent(principal.tenantId(), unused -> new TenantCounters())
                .acknowledgedCount
                .incrementAndGet();
        return updated;
    }

    public void deleteValidation(PlatformAuthPrincipal principal, String id) {
        enforceTenantOwnership(principal, id);
        boolean deleted = repository.deleteCascade(id, principal.tenantId());
        if (!deleted) {
            throw new NotFoundException(
                    "VALIDATION_NOT_FOUND", "Validation record not found: " + id);
        }
        usageByTenant
                .computeIfAbsent(principal.tenantId(), unused -> new TenantCounters())
                .deletedCount
                .incrementAndGet();
    }

    public boolean setDegradedMode(String tenantId, boolean enabled) {
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
        return enabled;
    }

    public boolean isDegradedMode(String tenantId) {
        return degradedTenants.contains(tenantId);
    }

    public TenantUsageSnapshot getUsage(String tenantId) {
        TenantCounters counters = usageByTenant.get(tenantId);
        if (counters == null) {
            return new TenantUsageSnapshot(
                    tenantId, 0L, 0L, 0L, 0L, 0L, 0L, 0L, degradedTenants.contains(tenantId));
        }
        return new TenantUsageSnapshot(
                tenantId,
                counters.totalValidations.get(),
                counters.compliantCount.get(),
                counters.nonCompliantCount.get(),
                counters.degradedCount.get(),
                counters.acknowledgedCount.get(),
                counters.deletedCount.get(),
                counters.totalBytesProcessed.get(),
                degradedTenants.contains(tenantId));
    }

    public boolean verifyAuditChain(List<ValidationAuditEntry> entries, ValidationRecord record) {
        if (entries == null || entries.isEmpty()) {
            return false;
        }
        String expectedPrev = GENESIS_CHECKSUM;
        for (int i = 0; i < entries.size(); i++) {
            ValidationAuditEntry entry = entries.get(i);
            if (!MessageDigest.isEqual(
                    expectedPrev.getBytes(StandardCharsets.UTF_8),
                    entry.previousChecksum().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            String stageState = (i == 0) ? STATE_VALIDATED : STATE_ACKNOWLEDGED;
            String recomputed =
                    computeAuditChecksum(
                            entry.previousChecksum(),
                            entry.validationId(),
                            entry.tenantId(),
                            entry.sequenceNum(),
                            entry.eventType(),
                            record.payloadSha256(),
                            stageState);
            if (!MessageDigest.isEqual(
                    recomputed.getBytes(StandardCharsets.UTF_8),
                    entry.entryChecksum().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            expectedPrev = entry.entryChecksum();
        }
        return MessageDigest.isEqual(
                expectedPrev.getBytes(StandardCharsets.UTF_8),
                record.auditChecksum().getBytes(StandardCharsets.UTF_8));
    }

    public String buildCanonicalWebhookPayload(
            String validationId,
            String tenantId,
            String payloadSha256,
            String conformanceLevel,
            boolean compliant,
            double confidenceScore,
            String auditChecksum) {
        return EVENT_TYPE
                + "|"
                + validationId
                + "|"
                + tenantId
                + "|"
                + payloadSha256
                + "|"
                + conformanceLevel
                + "|"
                + compliant
                + "|"
                + String.format(Locale.ROOT, "%.4f", confidenceScore)
                + "|"
                + auditChecksum;
    }

    public static String computeHmacSha256Hex(String secret, String payload) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Webhook secret must not be blank");
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    public static boolean verifyWebhookSignature(
            String secret, String payload, String providedSignatureHex) {
        if (secret == null
                || secret.isBlank()
                || payload == null
                || providedSignatureHex == null
                || providedSignatureHex.isBlank()) {
            return false;
        }
        String expected = computeHmacSha256Hex(secret, payload);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                providedSignatureHex
                        .trim()
                        .toLowerCase(Locale.ROOT)
                        .getBytes(StandardCharsets.UTF_8));
    }

    public static void validateWebhookUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Webhook URL must not be blank");
        }
        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Malformed webhook URL", ex);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("Webhook URL must use HTTPS scheme");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Webhook URL must specify a valid host");
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]")) {
            normalizedHost = normalizedHost.substring(1, normalizedHost.length() - 1);
        }
        if ("localhost".equals(normalizedHost)
                || normalizedHost.endsWith(".localhost")
                || normalizedHost.endsWith(".local")
                || normalizedHost.endsWith(".internal")
                || "metadata.google.internal".equals(normalizedHost)) {
            throw new IllegalArgumentException(
                    "Webhook URL host is blocked by SSRF policy: " + host);
        }
        if (isPrivateOrLoopbackLiteral(normalizedHost)) {
            throw new IllegalArgumentException(
                    "Webhook URL target IP is blocked by SSRF policy: " + host);
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(normalizedHost);
            for (InetAddress addr : resolved) {
                if (isBlockedAddress(addr)) {
                    throw new IllegalArgumentException(
                            "Webhook URL resolves to a blocked private or loopback address");
                }
            }
        } catch (UnknownHostException ignored) {
            // Allow syntactically valid non-private public hostnames when DNS is unavailable
            // offline.
        }
    }

    private void validateWebhookConfig(WebhookConfig webhook) {
        validateWebhookUrl(webhook.url());
        if (webhook.secret() == null || webhook.secret().trim().length() < 16) {
            throw new IllegalArgumentException(
                    "Webhook secret must be at least 16 characters long");
        }
    }

    private void enforceTenantOwnership(PlatformAuthPrincipal principal, String validationId) {
        Optional<String> ownerOpt = repository.findOwnerTenant(validationId);
        if (ownerOpt.isEmpty()) {
            throw new NotFoundException(
                    "VALIDATION_NOT_FOUND", "Validation record not found: " + validationId);
        }
        if (!principal.tenantId().equals(ownerOpt.get())) {
            throw new PlatformAuthException(
                    403,
                    PlatformAuthGuard.CODE_TENANT_MISMATCH,
                    "Validation record belongs to a different tenant");
        }
    }

    private record EvaluationOutcome(
            boolean compliant, double confidenceScore, List<ComplianceFinding> findings) {}

    private EvaluationOutcome evaluateFullPdfBox(byte[] pdfBytes, String conformanceLevel) {
        if (!hasPdfHeader(pdfBytes)) {
            throw new IllegalArgumentException(
                    "Payload is not a valid PDF document (missing %PDF- header)");
        }
        List<ComplianceFinding> findings = new ArrayList<>();
        int passedChecks = 0;
        int totalChecks = 5;

        try (PDDocument document = Loader.loadPDF(pdfBytes)) {
            PDDocumentCatalog catalog = document.getDocumentCatalog();
            int pageCount = document.getNumberOfPages();
            if (catalog == null || pageCount <= 0) {
                findings.add(
                        new ComplianceFinding(
                                "PDFA3-STRUCT-001",
                                "ERROR",
                                "Document catalog or page tree is missing pages",
                                "object:catalog/pages"));
            } else {
                passedChecks++;
            }

            if (catalog != null) {
                PDMetadata metadata = catalog.getMetadata();
                if (metadata == null) {
                    findings.add(
                            new ComplianceFinding(
                                    "PDFA3-XMP-002",
                                    "ERROR",
                                    "Missing XMP metadata stream required by ISO 19005-3",
                                    "object:catalog/stream:metadata"));
                } else {
                    String xmpText = new String(metadata.toByteArray(), StandardCharsets.UTF_8);
                    boolean hasPart3 =
                            xmpText.contains("pdfaid:part>3<")
                                    || xmpText.contains("pdfaid:part=\"3\"");
                    String expectedSuffix =
                            conformanceLevel.substring(conformanceLevel.length() - 1);
                    boolean hasConformance =
                            xmpText.contains("pdfaid:conformance>" + expectedSuffix + "<")
                                    || xmpText.contains(
                                            "pdfaid:conformance=\"" + expectedSuffix + "\"")
                                    || xmpText.contains("pdfaid:conformance");
                    if (!hasPart3 || !hasConformance) {
                        findings.add(
                                new ComplianceFinding(
                                        "PDFA3-XMP-002",
                                        "ERROR",
                                        "XMP metadata stream lacks valid pdfaid:part=3 or pdfaid:conformance declaration",
                                        "object:catalog/stream:metadata"));
                    } else {
                        passedChecks++;
                    }
                }

                boolean allFontsEmbedded = true;
                for (int pageIndex = 0; pageIndex < pageCount; pageIndex++) {
                    PDPage page = document.getPage(pageIndex);
                    PDResources resources = page.getResources();
                    if (resources == null) {
                        continue;
                    }
                    for (COSName fontKey : resources.getFontNames()) {
                        PDFont font = resources.getFont(fontKey);
                        if (font != null && !font.isEmbedded()) {
                            allFontsEmbedded = false;
                            findings.add(
                                    new ComplianceFinding(
                                            "PDFA3-FONT-003",
                                            "ERROR",
                                            "Unembedded font detected: " + font.getName(),
                                            "page:"
                                                    + (pageIndex + 1)
                                                    + "/font:"
                                                    + fontKey.getName()));
                        }
                    }
                }
                if (allFontsEmbedded) {
                    passedChecks++;
                }

                List<PDOutputIntent> outputIntents = catalog.getOutputIntents();
                boolean hasIccProfile = false;
                if (outputIntents != null) {
                    for (PDOutputIntent intent : outputIntents) {
                        if (intent != null && intent.getDestOutputIntent() != null) {
                            hasIccProfile = true;
                            break;
                        }
                    }
                }
                if (!hasIccProfile) {
                    findings.add(
                            new ComplianceFinding(
                                    "PDFA3-ICC-004",
                                    "ERROR",
                                    "Missing ICC OutputIntent profile stream required for device-independent color",
                                    "object:catalog/outputIntents"));
                } else {
                    passedChecks++;
                }

                boolean attachmentsValid = true;
                PDDocumentNameDictionary names = catalog.getNames();
                if (names != null) {
                    PDEmbeddedFilesNameTreeNode efTree = names.getEmbeddedFiles();
                    if (efTree != null) {
                        Map<String, PDComplexFileSpecification> embeddedMap = efTree.getNames();
                        if (embeddedMap != null) {
                            for (Map.Entry<String, PDComplexFileSpecification> entry :
                                    embeddedMap.entrySet()) {
                                PDComplexFileSpecification spec = entry.getValue();
                                String afRel =
                                        spec == null
                                                ? null
                                                : spec.getCOSObject()
                                                        .getNameAsString(
                                                                COSName.getPDFName(
                                                                        "AFRelationship"));
                                if (afRel == null || !VALID_AF_RELATIONSHIPS.contains(afRel)) {
                                    attachmentsValid = false;
                                    findings.add(
                                            new ComplianceFinding(
                                                    "PDFA3-AF-005",
                                                    "ERROR",
                                                    "Embedded file lacks valid ISO 19005-3 AFRelationship entry",
                                                    "object:catalog/names/embeddedFiles:"
                                                            + entry.getKey()));
                                }
                            }
                        }
                    }
                }
                if (attachmentsValid) {
                    passedChecks++;
                }
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "Corrupt or unreadable PDF payload: " + ex.getMessage(), ex);
        }

        boolean compliant = findings.stream().noneMatch(f -> "ERROR".equals(f.severity()));
        double baseConfidence = 0.80 + (0.20 * ((double) passedChecks / totalChecks));
        double calibrated =
                Math.round(Math.min(1.0, Math.max(0.0, baseConfidence)) * 10000.0) / 10000.0;
        return new EvaluationOutcome(compliant, calibrated, List.copyOf(findings));
    }

    private EvaluationOutcome evaluateDegradedFallback(byte[] pdfBytes, String conformanceLevel) {
        if (!hasPdfHeader(pdfBytes)) {
            throw new IllegalArgumentException(
                    "Payload is not a valid PDF document (missing %PDF- header)");
        }
        List<ComplianceFinding> findings = new ArrayList<>();
        String asciiSample = new String(pdfBytes, StandardCharsets.ISO_8859_1);
        boolean hasEof = asciiSample.contains("%%EOF");
        boolean hasRoot = asciiSample.contains("/Root") || asciiSample.contains("/Catalog");
        boolean hasXmpHint = asciiSample.contains("pdfaid:part");

        if (!hasEof) {
            findings.add(
                    new ComplianceFinding(
                            "PDFA3-DEGRADED-EOF",
                            "ERROR",
                            "Deterministic fallback did not locate %%EOF trailer marker",
                            "stream:trailer"));
        }
        if (!hasRoot) {
            findings.add(
                    new ComplianceFinding(
                            "PDFA3-DEGRADED-ROOT",
                            "ERROR",
                            "Deterministic fallback did not locate /Root or /Catalog dictionary",
                            "object:catalog"));
        }
        findings.add(
                new ComplianceFinding(
                        "PDFA3-DEGRADED-MODE",
                        "WARNING",
                        "Tenant degraded fallback active; deep font and ICC stream inspection deferred for "
                                + conformanceLevel,
                        "bytes:0-" + Math.min(pdfBytes.length, 32)));

        boolean compliant = hasEof && hasRoot && hasXmpHint;
        double confidence = compliant ? 0.65 : 0.45;
        return new EvaluationOutcome(compliant, confidence, List.copyOf(findings));
    }

    private void recordValidationUsage(
            String tenantId, boolean compliant, boolean degraded, long payloadBytes) {
        TenantCounters counters =
                usageByTenant.computeIfAbsent(tenantId, unused -> new TenantCounters());
        counters.totalValidations.incrementAndGet();
        if (compliant) {
            counters.compliantCount.incrementAndGet();
        } else {
            counters.nonCompliantCount.incrementAndGet();
        }
        if (degraded) {
            counters.degradedCount.incrementAndGet();
        }
        counters.totalBytesProcessed.addAndGet(payloadBytes);
    }

    private static String normalizeConformanceLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "PDF/A-3B";
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_CONFORMANCE_LEVELS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "Unsupported conformanceLevel: "
                            + raw
                            + " (allowed: PDF/A-3A, PDF/A-3B, PDF/A-3U)");
        }
        return normalized;
    }

    private static byte[] decodePdfPayload(String pdfBase64) {
        if (pdfBase64 == null || pdfBase64.isBlank()) {
            throw new IllegalArgumentException("pdfBase64 payload must not be empty");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(pdfBase64.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("pdfBase64 is not valid Base64", ex);
        }
        if (decoded.length == 0) {
            throw new IllegalArgumentException("Decoded PDF payload must not be empty");
        }
        if (decoded.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Decoded PDF payload exceeds 50 MB limit");
        }
        return decoded;
    }

    private static boolean hasPdfHeader(byte[] bytes) {
        return bytes.length >= 5
                && bytes[0] == '%'
                && bytes[1] == 'P'
                && bytes[2] == 'D'
                && bytes[3] == 'F'
                && bytes[4] == '-';
    }

    private static boolean isPrivateOrLoopbackLiteral(String host) {
        if ("::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host) || "::".equals(host)) {
            return true;
        }
        if (host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) {
            return host.contains(":");
        }
        String[] parts = host.split("\\.");
        if (parts.length == 4) {
            try {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                int c = Integer.parseInt(parts[2]);
                int d = Integer.parseInt(parts[3]);
                if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
                    return true;
                }
                if (a == 0 || a == 10 || a == 127) {
                    return true;
                }
                if (a == 169 && b == 254) {
                    return true;
                }
                if (a == 172 && b >= 16 && b <= 31) {
                    return true;
                }
                if (a == 192 && b == 168) {
                    return true;
                }
                if (a == 100 && b >= 64 && b <= 127) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean isBlockedAddress(InetAddress addr) {
        if (addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isAnyLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (addr instanceof Inet4Address && raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            return b0 == 10
                    || b0 == 127
                    || (b0 == 169 && b1 == 254)
                    || (b0 == 172 && b1 >= 16 && b1 <= 31)
                    || (b0 == 192 && b1 == 168)
                    || (b0 == 100 && b1 >= 64 && b1 <= 127);
        }
        if (addr instanceof Inet6Address && raw.length == 16) {
            int firstByte = raw[0] & 0xFF;
            return (firstByte & 0xFE) == 0xFC;
        }
        return false;
    }

    private static String computeAuditChecksum(
            String previousChecksum,
            String validationId,
            String tenantId,
            long sequenceNum,
            String eventType,
            String payloadSha256,
            String state) {
        String preimage =
                previousChecksum
                        + "|"
                        + validationId
                        + "|"
                        + tenantId
                        + "|"
                        + sequenceNum
                        + "|"
                        + eventType
                        + "|"
                        + payloadSha256
                        + "|"
                        + state;
        return sha256Hex(preimage.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data));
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

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON payload", ex);
        }
    }
}
