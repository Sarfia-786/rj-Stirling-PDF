package stirling.software.SPDF.r38airouter;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRouterTenantUsage;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingAuditTransition;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.AiRoutingTraceRecord;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.DegradedModeResponse;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.DlpViolation;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.ModelCandidate;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.RoutePromptRequest;
import stirling.software.SPDF.r38airouter.R38AiRouterModels.UpdateTraceStateRequest;

/**
 * Core R38 Unified AI Router and DLP Guardrails service implementing Pareto cost-latency-quality
 * model selection, pre-flight secret/PII DLP scanning, SHA-256 audit hash chaining, HmacSHA256
 * routing decision receipts, and per-tenant [SES-2] local fallback mode.
 */
@Service
public class R38AiRouterService {

    public static final String CONTRACT_ID = "contracts.ai.router.openai.v1";
    public static final String EVENT_TYPE = R38AiRouterRepository.EVENT_TYPE;
    public static final String LOCAL_FALLBACK_MODEL = "stirling-local-llama3-8b-q4";
    public static final String LOCAL_FALLBACK_PROVIDER = "local-ses2";
    public static final String GENESIS_HASH = "0".repeat(64);

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Set<String> ALLOWED_DLP_MODES = Set.of("BLOCK", "REDACT", "AUDIT_ONLY");
    private static final Set<String> ALLOWED_STATES =
            Set.of("ROUTED", "COMPLETED", "FAILED", "CANCELLED", "ARCHIVED", "DLP_BLOCKED");

    private static final Pattern AWS_KEY_PATTERN = Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b");
    private static final Pattern PRIVATE_KEY_PATTERN =
            Pattern.compile(
                    "-----BEGIN (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----[\\s\\S]*?(?:-----END (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----|$)");
    private static final Pattern SSN_PATTERN =
            Pattern.compile("\\b(?!000|666|9\\d{2})\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}\\b");
    private static final Pattern PAYMENT_CARD_PATTERN =
            Pattern.compile("(?<!\\d)(?:\\d[ -]*?){13,19}(?!\\d)");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");

    private static final List<ModelCandidate> DEFAULT_CATALOG =
            List.of(
                    new ModelCandidate("gpt-4.1-mini", "openai", 0.0004, 420, 0.87, false),
                    new ModelCandidate("gpt-4.1", "openai", 0.0020, 780, 0.95, false),
                    new ModelCandidate("gemini-2.5-flash", "google", 0.0003, 360, 0.88, false),
                    new ModelCandidate("gemini-2.5-pro", "google", 0.0018, 840, 0.96, false),
                    new ModelCandidate("claude-3.7-sonnet", "anthropic", 0.0030, 920, 0.97, false),
                    new ModelCandidate(
                            LOCAL_FALLBACK_MODEL,
                            LOCAL_FALLBACK_PROVIDER,
                            0.00005,
                            190,
                            0.78,
                            true));

    private final R38AiRouterRepository repository;
    private final byte[] hmacSecret;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();

    @Autowired
    public R38AiRouterService(
            R38AiRouterRepository repository,
            @Value("${stirling.r38.airouter.hmac-secret:}") String configuredSecret) {
        this(repository, resolveSecretBytes(configuredSecret));
    }

    public R38AiRouterService(R38AiRouterRepository repository, byte[] hmacSecret) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        if (hmacSecret == null || hmacSecret.length < 32) {
            throw new IllegalArgumentException("HMAC signing key must be at least 32 bytes");
        }
        this.hmacSecret = hmacSecret.clone();
    }

    public record RouteExecutionResult(AiRoutingTraceRecord trace, boolean idempotentReplay) {}

    public record TraceDetailsResult(
            AiRoutingTraceRecord trace,
            List<AiRoutingAuditTransition> auditTrail,
            boolean receiptVerified,
            boolean auditChainVerified) {}

    public static final class InvalidRoutingRequestException extends RuntimeException {
        private final String errorCode;

        public InvalidRoutingRequestException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class DlpBlockedException extends RuntimeException {
        private final AiRoutingTraceRecord blockedTrace;

        public DlpBlockedException(String message, AiRoutingTraceRecord blockedTrace) {
            super(message);
            this.blockedTrace = blockedTrace;
        }

        public AiRoutingTraceRecord getBlockedTrace() {
            return blockedTrace;
        }
    }

    public static final class ConflictException extends RuntimeException {
        private final String errorCode;

        public ConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class TenantAccessDeniedException extends RuntimeException {
        public TenantAccessDeniedException(String message) {
            super(message);
        }
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public RouteExecutionResult routePrompt(
            String tenantId, String actorId, RoutePromptRequest request) {
        long startNanos = System.nanoTime();
        validateRoutingRequest(request);

        String dlpMode = normalizeDlpMode(request.dlpMode());
        String idempotencyKey =
                (request.idempotencyKey() == null || request.idempotencyKey().isBlank())
                        ? "auto-" + UUID.randomUUID()
                        : request.idempotencyKey().trim();
        int estimatedTokens =
                request.estimatedTokens() == null
                        ? Math.max(128, (request.prompt().length() / 4) + 64)
                        : request.estimatedTokens();
        double maxCostUsd = request.maxCostUsd() == null ? Double.MAX_VALUE : request.maxCostUsd();
        int maxLatencyMs =
                request.maxLatencyMs() == null ? Integer.MAX_VALUE : request.maxLatencyMs();
        double minQualityScore =
                request.minQualityScore() == null ? 0.0 : request.minQualityScore();

        String payloadSha256 =
                computePayloadSha256(
                        request.prompt(),
                        dlpMode,
                        maxCostUsd,
                        maxLatencyMs,
                        minQualityScore,
                        estimatedTokens,
                        request.candidates());

        Optional<AiRoutingTraceRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey);
        if (existingOpt.isPresent()) {
            AiRoutingTraceRecord existing = existingOpt.get();
            if (!MessageDigest.isEqual(
                    existing.payloadSha256().getBytes(StandardCharsets.UTF_8),
                    payloadSha256.getBytes(StandardCharsets.UTF_8))) {
                throw new ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a different request payload");
            }
            if (existing.dlpBlocked()) {
                throw new DlpBlockedException(
                        "Prompt blocked by DLP guardrails (replayed trace " + existing.id() + ")",
                        existing);
            }
            return new RouteExecutionResult(existing, true);
        }

        DlpScanOutcome dlpOutcome = scanPromptDlp(request.prompt(), dlpMode);
        Instant now = Instant.now();
        String traceId = "rt_" + UUID.randomUUID().toString().replace("-", "");

        if (dlpOutcome.blocked()) {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            AiRoutingAuditTransition auditEntry =
                    buildAuditEntry(
                            traceId,
                            tenantId,
                            1,
                            null,
                            "DLP_BLOCKED",
                            actorId,
                            "Blocked by pre-flight DLP guardrails ("
                                    + dlpOutcome.violations().size()
                                    + " findings)",
                            GENESIS_HASH,
                            now);
            String receiptHmac =
                    computeRoutingReceiptHmac(
                            traceId,
                            tenantId,
                            "DLP_BLOCKED",
                            "dlp-guardrail",
                            0.0,
                            0,
                            0.0,
                            true,
                            false,
                            auditEntry.entryHash());
            AiRoutingTraceRecord blockedTrace =
                    new AiRoutingTraceRecord(
                            traceId,
                            tenantId,
                            idempotencyKey,
                            payloadSha256,
                            "DLP_BLOCKED",
                            1L,
                            "DLP_BLOCKED",
                            "dlp-guardrail",
                            0.0,
                            0,
                            0.0,
                            true,
                            dlpOutcome.violations().size(),
                            dlpMode,
                            dlpOutcome.sanitizedPrompt(),
                            dlpOutcome.violations(),
                            receiptHmac,
                            auditEntry.entryHash(),
                            false,
                            elapsedMs,
                            actorId,
                            now,
                            now,
                            EVENT_TYPE);
            repository.createTrace(blockedTrace, auditEntry);
            throw new DlpBlockedException(
                    "Prompt blocked by pre-flight DLP guardrails ("
                            + dlpOutcome.violations().size()
                            + " sensitive pattern(s) detected)",
                    blockedTrace);
        }

        boolean degraded = degradedTenants.contains(tenantId);
        List<ModelCandidate> catalog =
                (request.candidates() == null || request.candidates().isEmpty())
                        ? DEFAULT_CATALOG
                        : request.candidates();

        ModelCandidate selected;
        double selectedEstimatedCost;
        if (degraded) {
            selected = selectLocalFallbackModel(catalog);
            selectedEstimatedCost = computeEstimatedCost(selected, estimatedTokens);
        } else {
            selected =
                    selectParetoOptimalModel(
                            catalog, estimatedTokens, maxCostUsd, maxLatencyMs, minQualityScore);
            selectedEstimatedCost = computeEstimatedCost(selected, estimatedTokens);
        }

        long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        String reason =
                degraded
                        ? "[SES-2] Deterministic local fallback routing under tenant degraded mode"
                        : "Pareto-optimal model selected under " + CONTRACT_ID;
        AiRoutingAuditTransition initialAudit =
                buildAuditEntry(
                        traceId, tenantId, 1, null, "ROUTED", actorId, reason, GENESIS_HASH, now);
        String receiptHmac =
                computeRoutingReceiptHmac(
                        traceId,
                        tenantId,
                        selected.modelId(),
                        selected.provider(),
                        selectedEstimatedCost,
                        selected.expectedLatencyMs(),
                        selected.qualityScore(),
                        false,
                        degraded,
                        initialAudit.entryHash());

        AiRoutingTraceRecord trace =
                new AiRoutingTraceRecord(
                        traceId,
                        tenantId,
                        idempotencyKey,
                        payloadSha256,
                        "ROUTED",
                        1L,
                        selected.modelId(),
                        selected.provider(),
                        selectedEstimatedCost,
                        selected.expectedLatencyMs(),
                        selected.qualityScore(),
                        false,
                        dlpOutcome.violations().size(),
                        dlpMode,
                        dlpOutcome.sanitizedPrompt(),
                        dlpOutcome.violations(),
                        receiptHmac,
                        initialAudit.entryHash(),
                        degraded,
                        elapsedMs,
                        actorId,
                        now,
                        now,
                        EVENT_TYPE);

        try {
            repository.createTrace(trace, initialAudit);
        } catch (R38AiRouterRepository.DuplicateIdempotencyException ex) {
            throw new ConflictException("IDEMPOTENCY_CONFLICT", ex.getMessage());
        }
        return new RouteExecutionResult(trace, false);
    }

    public TraceDetailsResult getTraceDetails(String tenantId, String traceId) {
        AiRoutingTraceRecord trace = loadAuthorizedTrace(tenantId, traceId);
        List<AiRoutingAuditTransition> trail = repository.findAuditTrail(tenantId, traceId);
        boolean receiptValid = verifyRoutingReceipt(trace);
        boolean chainValid = verifyAuditChain(trail, trace.auditChecksum());
        return new TraceDetailsResult(trace, trail, receiptValid, chainValid);
    }

    public AiRoutingTraceRecord updateTraceState(
            String tenantId, String traceId, String actorId, UpdateTraceStateRequest request) {
        if (request == null
                || request.nextState() == null
                || request.nextState().isBlank()
                || request.expectedVersion() == null) {
            throw new InvalidRoutingRequestException(
                    "INVALID_STATE_UPDATE", "nextState and expectedVersion are required");
        }
        String normalizedState = request.nextState().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_STATES.contains(normalizedState)) {
            throw new InvalidRoutingRequestException(
                    "INVALID_STATE", "Unsupported trace state: " + request.nextState());
        }

        AiRoutingTraceRecord current = loadAuthorizedTrace(tenantId, traceId);
        if (current.version() != request.expectedVersion()) {
            throw new ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Expected version "
                            + request.expectedVersion()
                            + " does not match current version "
                            + current.version());
        }

        List<AiRoutingAuditTransition> trail = repository.findAuditTrail(tenantId, traceId);
        int nextSeq = trail.size() + 1;
        String prevHash = trail.isEmpty() ? GENESIS_HASH : trail.get(trail.size() - 1).entryHash();
        Instant now = Instant.now();
        String reason =
                (request.reason() == null || request.reason().isBlank())
                        ? "State transitioned to " + normalizedState
                        : request.reason().trim();

        AiRoutingAuditTransition nextAudit =
                buildAuditEntry(
                        traceId,
                        tenantId,
                        nextSeq,
                        current.state(),
                        normalizedState,
                        actorId,
                        reason,
                        prevHash,
                        now);

        try {
            return repository.updateState(
                    tenantId,
                    traceId,
                    request.expectedVersion(),
                    normalizedState,
                    nextAudit.entryHash(),
                    now,
                    nextAudit);
        } catch (R38AiRouterRepository.OptimisticLockException ex) {
            throw new ConflictException("OPTIMISTIC_LOCK_CONFLICT", ex.getMessage());
        } catch (R38AiRouterRepository.TraceNotFoundException ex) {
            throw new NotFoundException(ex.getMessage());
        }
    }

    public void deleteTrace(String tenantId, String traceId) {
        loadAuthorizedTrace(tenantId, traceId);
        boolean deleted = repository.deleteCascade(tenantId, traceId);
        if (!deleted) {
            throw new NotFoundException("Trace not found: " + traceId);
        }
    }

    public AiRouterTenantUsage getTenantUsage(String tenantId) {
        return repository.computeTenantUsage(tenantId);
    }

    public DegradedModeResponse setDegradedMode(
            String tenantId, boolean enabled, String actorId, String reason) {
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
        return new DegradedModeResponse(
                tenantId, enabled, LOCAL_FALLBACK_MODEL, actorId, Instant.now());
    }

    public boolean isDegradedMode(String tenantId) {
        return degradedTenants.contains(tenantId);
    }

    public boolean verifyRoutingReceipt(AiRoutingTraceRecord trace) {
        if (trace == null || trace.routingReceiptHmac() == null) {
            return false;
        }
        List<AiRoutingAuditTransition> trail =
                repository.findAuditTrail(trace.tenantId(), trace.id());
        String initialHash = trail.isEmpty() ? trace.auditChecksum() : trail.get(0).entryHash();
        String expected =
                computeRoutingReceiptHmac(
                        trace.id(),
                        trace.tenantId(),
                        trace.selectedModel(),
                        trace.provider(),
                        trace.estimatedCostUsd(),
                        trace.estimatedLatencyMs(),
                        trace.qualityScore(),
                        trace.dlpBlocked(),
                        trace.degradedFallbackUsed(),
                        initialHash);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                trace.routingReceiptHmac().getBytes(StandardCharsets.UTF_8));
    }

    public boolean verifyAuditChain(
            List<AiRoutingAuditTransition> trail, String expectedLatestChecksum) {
        if (trail == null || trail.isEmpty() || expectedLatestChecksum == null) {
            return false;
        }
        String prevHash = GENESIS_HASH;
        for (int i = 0; i < trail.size(); i++) {
            AiRoutingAuditTransition entry = trail.get(i);
            if (entry.sequenceNo() != i + 1) {
                return false;
            }
            if (!MessageDigest.isEqual(
                    prevHash.getBytes(StandardCharsets.UTF_8),
                    entry.previousHash().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            String recomputed =
                    computeAuditHash(
                            entry.previousHash(),
                            entry.traceId(),
                            entry.tenantId(),
                            entry.sequenceNo(),
                            entry.previousState(),
                            entry.newState(),
                            entry.actorId(),
                            entry.reason(),
                            entry.occurredAt());
            if (!MessageDigest.isEqual(
                    recomputed.getBytes(StandardCharsets.UTF_8),
                    entry.entryHash().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            prevHash = entry.entryHash();
        }
        return MessageDigest.isEqual(
                prevHash.getBytes(StandardCharsets.UTF_8),
                expectedLatestChecksum.getBytes(StandardCharsets.UTF_8));
    }

    public List<ModelCandidate> computeParetoFrontier(
            List<ModelCandidate> candidates, int estimatedTokens) {
        List<ModelCandidate> frontier = new ArrayList<>();
        for (ModelCandidate candidate : candidates) {
            double cCost = computeEstimatedCost(candidate, estimatedTokens);
            boolean dominated = false;
            for (ModelCandidate other : candidates) {
                if (other == candidate) {
                    continue;
                }
                double oCost = computeEstimatedCost(other, estimatedTokens);
                boolean noWorseAll =
                        oCost <= cCost
                                && other.expectedLatencyMs() <= candidate.expectedLatencyMs()
                                && other.qualityScore() >= candidate.qualityScore();
                boolean strictlyBetterOne =
                        oCost < cCost
                                || other.expectedLatencyMs() < candidate.expectedLatencyMs()
                                || other.qualityScore() > candidate.qualityScore();
                if (noWorseAll && strictlyBetterOne) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) {
                frontier.add(candidate);
            }
        }
        return List.copyOf(frontier);
    }

    private ModelCandidate selectParetoOptimalModel(
            List<ModelCandidate> catalog,
            int estimatedTokens,
            double maxCostUsd,
            int maxLatencyMs,
            double minQualityScore) {
        List<ModelCandidate> feasible =
                catalog.stream()
                        .filter(
                                c ->
                                        computeEstimatedCost(c, estimatedTokens) <= maxCostUsd
                                                && c.expectedLatencyMs() <= maxLatencyMs
                                                && c.qualityScore() >= minQualityScore)
                        .toList();

        if (feasible.isEmpty()) {
            throw new InvalidRoutingRequestException(
                    "NO_FEASIBLE_MODEL",
                    "No model candidate satisfies maxCostUsd="
                            + maxCostUsd
                            + ", maxLatencyMs="
                            + maxLatencyMs
                            + ", minQualityScore="
                            + minQualityScore);
        }

        List<ModelCandidate> paretoFrontier = computeParetoFrontier(feasible, estimatedTokens);
        double minCost =
                paretoFrontier.stream()
                        .mapToDouble(c -> computeEstimatedCost(c, estimatedTokens))
                        .min()
                        .orElse(0.0);
        double maxCost =
                paretoFrontier.stream()
                        .mapToDouble(c -> computeEstimatedCost(c, estimatedTokens))
                        .max()
                        .orElse(minCost);
        int minLat =
                paretoFrontier.stream().mapToInt(ModelCandidate::expectedLatencyMs).min().orElse(0);
        int maxLat =
                paretoFrontier.stream()
                        .mapToInt(ModelCandidate::expectedLatencyMs)
                        .max()
                        .orElse(minLat);
        double minQual =
                paretoFrontier.stream().mapToDouble(ModelCandidate::qualityScore).min().orElse(0.0);
        double maxQual =
                paretoFrontier.stream()
                        .mapToDouble(ModelCandidate::qualityScore)
                        .max()
                        .orElse(minQual);

        return paretoFrontier.stream()
                .max(
                        Comparator.comparingDouble(
                                        (ModelCandidate c) ->
                                                paretoUtility(
                                                        c,
                                                        estimatedTokens,
                                                        minCost,
                                                        maxCost,
                                                        minLat,
                                                        maxLat,
                                                        minQual,
                                                        maxQual))
                                .thenComparing(ModelCandidate::qualityScore)
                                .thenComparing(
                                        Comparator.comparing(ModelCandidate::modelId).reversed()))
                .orElseThrow();
    }

    private static double paretoUtility(
            ModelCandidate c,
            int estimatedTokens,
            double minCost,
            double maxCost,
            int minLat,
            int maxLat,
            double minQual,
            double maxQual) {
        double cost = computeEstimatedCost(c, estimatedTokens);
        double normCost =
                (maxCost == minCost) ? 1.0 : 1.0 - ((cost - minCost) / (maxCost - minCost));
        double normLat =
                (maxLat == minLat)
                        ? 1.0
                        : 1.0 - ((double) (c.expectedLatencyMs() - minLat) / (maxLat - minLat));
        double normQual =
                (maxQual == minQual) ? 1.0 : ((c.qualityScore() - minQual) / (maxQual - minQual));
        return (0.45 * normQual) + (0.30 * normCost) + (0.25 * normLat);
    }

    private static ModelCandidate selectLocalFallbackModel(List<ModelCandidate> catalog) {
        return catalog.stream()
                .filter(ModelCandidate::localFallbackCapable)
                .min(Comparator.comparing(ModelCandidate::modelId))
                .orElse(
                        new ModelCandidate(
                                LOCAL_FALLBACK_MODEL,
                                LOCAL_FALLBACK_PROVIDER,
                                0.00005,
                                190,
                                0.78,
                                true));
    }

    private static double computeEstimatedCost(ModelCandidate c, int estimatedTokens) {
        double raw = c.costPer1kTokensUsd() * (estimatedTokens / 1000.0);
        return Math.round(raw * 1_000_000.0) / 1_000_000.0;
    }

    private record DlpScanOutcome(
            boolean blocked, String sanitizedPrompt, List<DlpViolation> violations) {}

    private DlpScanOutcome scanPromptDlp(String prompt, String dlpMode) {
        List<DlpViolation> rawFindings = new ArrayList<>();
        scanPattern(
                prompt,
                PRIVATE_KEY_PATTERN,
                "DLP_PRIVATE_KEY",
                "PRIVATE_KEY",
                "CRITICAL",
                rawFindings);
        scanPattern(
                prompt, AWS_KEY_PATTERN, "DLP_AWS_KEY", "AWS_ACCESS_KEY", "CRITICAL", rawFindings);
        scanPattern(prompt, SSN_PATTERN, "DLP_SSN", "SSN", "HIGH", rawFindings);
        scanPaymentCards(prompt, rawFindings);
        scanPattern(prompt, EMAIL_PATTERN, "DLP_EMAIL", "EMAIL", "MEDIUM", rawFindings);

        rawFindings.sort(
                Comparator.comparingInt(DlpViolation::startIndex)
                        .thenComparingInt(v -> -(v.endIndex() - v.startIndex())));

        List<DlpViolation> nonOverlapping = new ArrayList<>();
        int lastEnd = -1;
        for (DlpViolation finding : rawFindings) {
            if (finding.startIndex() >= lastEnd) {
                nonOverlapping.add(finding);
                lastEnd = finding.endIndex();
            }
        }

        if (nonOverlapping.isEmpty()) {
            return new DlpScanOutcome(false, prompt, List.of());
        }

        if ("BLOCK".equals(dlpMode)) {
            return new DlpScanOutcome(true, redactPrompt(prompt, nonOverlapping), nonOverlapping);
        }
        if ("REDACT".equals(dlpMode)) {
            return new DlpScanOutcome(false, redactPrompt(prompt, nonOverlapping), nonOverlapping);
        }
        return new DlpScanOutcome(false, prompt, nonOverlapping);
    }

    private static void scanPattern(
            String text,
            Pattern pattern,
            String ruleId,
            String category,
            String severity,
            List<DlpViolation> out) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            out.add(
                    new DlpViolation(
                            ruleId,
                            category,
                            severity,
                            matcher.start(),
                            matcher.end(),
                            maskSnippet(matcher.group())));
        }
    }

    private static void scanPaymentCards(String text, List<DlpViolation> out) {
        Matcher matcher = PAYMENT_CARD_PATTERN.matcher(text);
        while (matcher.find()) {
            String candidate = matcher.group();
            String digits = candidate.replaceAll("[^0-9]", "");
            if (digits.length() >= 13 && digits.length() <= 19 && passesLuhn(digits)) {
                out.add(
                        new DlpViolation(
                                "DLP_PAYMENT_CARD",
                                "PAYMENT_CARD",
                                "HIGH",
                                matcher.start(),
                                matcher.end(),
                                maskSnippet(candidate)));
            }
        }
    }

    private static boolean passesLuhn(String digits) {
        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) {
                    n -= 9;
                }
            }
            sum += n;
            alternate = !alternate;
        }
        return sum % 10 == 0;
    }

    private static String redactPrompt(String prompt, List<DlpViolation> violations) {
        StringBuilder sb = new StringBuilder(prompt);
        for (int i = violations.size() - 1; i >= 0; i--) {
            DlpViolation v = violations.get(i);
            sb.replace(v.startIndex(), v.endIndex(), "[REDACTED:" + v.category() + "]");
        }
        return sb.toString();
    }

    private static String maskSnippet(String raw) {
        if (raw == null || raw.length() <= 6) {
            return "***";
        }
        return raw.substring(0, 3) + "***" + raw.substring(raw.length() - 2);
    }

    private AiRoutingTraceRecord loadAuthorizedTrace(String tenantId, String traceId) {
        Optional<String> ownerOpt = repository.findOwnerTenant(traceId);
        if (ownerOpt.isEmpty()) {
            throw new NotFoundException("Trace not found: " + traceId);
        }
        if (!ownerOpt.get().equals(tenantId)) {
            throw new TenantAccessDeniedException(
                    "Trace belongs to a different tenant and cannot be accessed");
        }
        return repository
                .findById(tenantId, traceId)
                .orElseThrow(() -> new NotFoundException("Trace not found: " + traceId));
    }

    private void validateRoutingRequest(RoutePromptRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new InvalidRoutingRequestException(
                    "BLANK_PROMPT", "Prompt text must not be null or blank");
        }
        if (request.maxCostUsd() != null && request.maxCostUsd() < 0.0) {
            throw new InvalidRoutingRequestException(
                    "INVALID_MAX_COST", "maxCostUsd must be non-negative");
        }
        if (request.maxLatencyMs() != null && request.maxLatencyMs() <= 0) {
            throw new InvalidRoutingRequestException(
                    "INVALID_MAX_LATENCY", "maxLatencyMs must be positive");
        }
        if (request.minQualityScore() != null
                && (request.minQualityScore() < 0.0 || request.minQualityScore() > 1.0)) {
            throw new InvalidRoutingRequestException(
                    "INVALID_MIN_QUALITY", "minQualityScore must be between 0.0 and 1.0");
        }
        if (request.estimatedTokens() != null && request.estimatedTokens() <= 0) {
            throw new InvalidRoutingRequestException(
                    "INVALID_TOKEN_ESTIMATE", "estimatedTokens must be positive");
        }
    }

    private static String normalizeDlpMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return "BLOCK";
        }
        String normalized = rawMode.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_DLP_MODES.contains(normalized)) {
            throw new InvalidRoutingRequestException(
                    "INVALID_DLP_MODE", "Unsupported dlpMode: " + rawMode);
        }
        return normalized;
    }

    private static AiRoutingAuditTransition buildAuditEntry(
            String traceId,
            String tenantId,
            int sequenceNo,
            String previousState,
            String newState,
            String actorId,
            String reason,
            String previousHash,
            Instant occurredAt) {
        String entryHash =
                computeAuditHash(
                        previousHash,
                        traceId,
                        tenantId,
                        sequenceNo,
                        previousState,
                        newState,
                        actorId,
                        reason,
                        occurredAt);
        return new AiRoutingAuditTransition(
                "aud_" + UUID.randomUUID().toString().replace("-", ""),
                traceId,
                tenantId,
                sequenceNo,
                previousState,
                newState,
                actorId,
                reason,
                previousHash,
                entryHash,
                occurredAt);
    }

    private static String computeAuditHash(
            String previousHash,
            String traceId,
            String tenantId,
            int sequenceNo,
            String previousState,
            String newState,
            String actorId,
            String reason,
            Instant occurredAt) {
        String canonical =
                String.join(
                        "|",
                        previousHash,
                        traceId,
                        tenantId,
                        Integer.toString(sequenceNo),
                        previousState == null ? "" : previousState,
                        newState,
                        actorId,
                        reason == null ? "" : reason,
                        occurredAt.toString());
        return sha256Hex(canonical);
    }

    private String computeRoutingReceiptHmac(
            String traceId,
            String tenantId,
            String selectedModel,
            String provider,
            double estimatedCostUsd,
            int estimatedLatencyMs,
            double qualityScore,
            boolean dlpBlocked,
            boolean degradedFallbackUsed,
            String initialAuditHash) {
        String payload =
                String.join(
                        "|",
                        CONTRACT_ID,
                        traceId,
                        tenantId,
                        selectedModel,
                        provider,
                        String.format(Locale.ROOT, "%.6f", estimatedCostUsd),
                        Integer.toString(estimatedLatencyMs),
                        String.format(Locale.ROOT, "%.4f", qualityScore),
                        Boolean.toString(dlpBlocked),
                        Boolean.toString(degradedFallbackUsed),
                        initialAuditHash);
        return hmacSha256Hex(payload);
    }

    private static String computePayloadSha256(
            String prompt,
            String dlpMode,
            double maxCostUsd,
            int maxLatencyMs,
            double minQualityScore,
            int estimatedTokens,
            List<ModelCandidate> candidates) {
        StringBuilder sb = new StringBuilder();
        sb.append(prompt)
                .append('|')
                .append(dlpMode)
                .append('|')
                .append(Double.toString(maxCostUsd))
                .append('|')
                .append(maxLatencyMs)
                .append('|')
                .append(Double.toString(minQualityScore))
                .append('|')
                .append(estimatedTokens);
        if (candidates != null) {
            for (ModelCandidate c : candidates) {
                sb.append('|')
                        .append(c.modelId())
                        .append(':')
                        .append(c.provider())
                        .append(':')
                        .append(c.costPer1kTokensUsd())
                        .append(':')
                        .append(c.expectedLatencyMs())
                        .append(':')
                        .append(c.qualityScore())
                        .append(':')
                        .append(c.localFallbackCapable());
            }
        }
        return sha256Hex(sb.toString());
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacSecret, HMAC_ALG));
            return toHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 algorithm unavailable", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] resolveSecretBytes(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }
}
