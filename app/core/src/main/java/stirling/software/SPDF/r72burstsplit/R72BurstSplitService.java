package stirling.software.SPDF.r72burstsplit;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.ApiErrorException;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.BurstSplitRuleRecord;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.CloudEventEnvelope;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.CreateBurstSplitRuleRequest;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.CreateBurstSplitRuleResult;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.UpdateBurstSplitRuleRequest;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.UsageEntry;
import stirling.software.SPDF.r72burstsplit.R72BurstSplitModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F72 (Automated Invoice/Check Burst Splitter).
 *
 * <p>Provides deterministic idempotency checks, optimistic locking, HMAC-SHA256 split rule
 * integrity signatures, tenant-scoped rate limiting, circuit breaking, usage metering, and
 * CloudEvents SSE streaming.
 */
@Service
public class R72BurstSplitService {

    private static final Set<String> VALID_DOCUMENT_CLASSES =
            Set.of("INVOICE", "CHECK_BATCH", "REMITTANCE", "STATEMENT");
    private static final Set<String> VALID_SPLIT_TRIGGERS =
            Set.of("BARCODE_QR", "REGEX_ANCHOR", "FIXED_PAGE_COUNT", "MICR_LINE");
    private static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "ACTIVE", "COMPLETED", "ARCHIVED");

    private static final int MIN_PAGES_PER_BURST = 1;
    private static final int MAX_PAGES_PER_BURST = 500;
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_OPEN_DURATION = Duration.ofSeconds(30);

    private final R72BurstSplitRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacKeyBytes;
    private final int maxRequestsPerWindow;
    private final Duration rateLimitWindow;

    private final ConcurrentHashMap<String, WindowCounter> rateWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitState> circuits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R72BurstSplitService(
            R72BurstSplitRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r72burstsplit.hmac-secret:r72-burst-split-default-hmac-key-32b}")
                    String hmacSecret) {
        this(repository, objectMapper, Clock.systemUTC(), hmacSecret, 120, Duration.ofMinutes(1));
    }

    public R72BurstSplitService(
            R72BurstSplitRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            String hmacSecret,
            int maxRequestsPerWindow,
            Duration rateLimitWindow) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacSecret == null || hmacSecret.isBlank()) {
            throw new IllegalArgumentException("hmacSecret must not be blank");
        }
        this.hmacKeyBytes = hmacSecret.getBytes(StandardCharsets.UTF_8);
        this.maxRequestsPerWindow = Math.max(1, maxRequestsPerWindow);
        this.rateLimitWindow =
                Objects.requireNonNull(rateLimitWindow, "rateLimitWindow must not be null");
    }

    public CreateBurstSplitRuleResult createRule(
            PlatformAuthPrincipal principal,
            String headerIdempotencyKey,
            CreateBurstSplitRuleRequest req) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);

        if (req == null) {
            throw new ApiErrorException(422, "INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey = resolveIdempotencyKey(headerIdempotencyKey, req.idempotencyKey());
        String ruleName = validateRuleName(req.ruleName());
        String documentClass = validateDocumentClass(req.documentClass());
        String splitTrigger = validateSplitTrigger(req.splitTrigger());
        int maxPages = validateMaxPagesPerBurst(req.maxPagesPerBurst());
        boolean extractVendorKey = req.extractVendorKey() == null || req.extractVendorKey();
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String payloadSha =
                computePayloadSha256(
                        ruleName, documentClass, splitTrigger, maxPages, extractVendorKey, status);

        Optional<BurstSplitRuleRecord> existing =
                repository.findByIdempotencyKey(tenantId, idempotencyKey);
        if (existing.isPresent()) {
            BurstSplitRuleRecord found = existing.get();
            if (!found.payloadSha256().equals(payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a different burst split rule payload");
            }
            CloudEventEnvelope event = buildEvent(tenantId, found.id(), "REPLAYED", found);
            return new CreateBurstSplitRuleResult(found, true, event);
        }

        Instant now = clock.instant();
        String id = "bst-" + UUID.randomUUID().toString().replace("-", "");
        String splitHmac =
                computeSplitHmac(
                        tenantId, id, ruleName, documentClass, splitTrigger, maxPages, status);

        BurstSplitRuleRecord created =
                new BurstSplitRuleRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        ruleName,
                        documentClass,
                        splitTrigger,
                        maxPages,
                        extractVendorKey,
                        splitHmac,
                        status,
                        payloadSha,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        repository.insert(created);
        repository.recordUsage(
                new UsageEntry(
                        "usg-" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        created.id(),
                        "CREATE_RULE",
                        principal.principalId(),
                        idempotencyKey,
                        maxPages,
                        201,
                        R72BurstSplitModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        recordCircuitSuccess(tenantId);

        CloudEventEnvelope event = buildEvent(tenantId, created.id(), "CREATED", created);
        broadcastEvent(tenantId, event);
        return new CreateBurstSplitRuleResult(created, false, event);
    }

    public List<BurstSplitRuleRecord> listRules(
            PlatformAuthPrincipal principal, String status, Integer limit, Integer offset) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);

        String normalizedStatus =
                status == null || status.isBlank() ? null : validateStatus(status);
        int safeLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        List<BurstSplitRuleRecord> result =
                repository.listByTenant(tenantId, normalizedStatus, safeLimit, safeOffset);
        recordCircuitSuccess(tenantId);
        return result;
    }

    public BurstSplitRuleRecord getRule(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);

        BurstSplitRuleRecord record =
                repository
                        .findById(tenantId, requireId(id))
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "RULE_NOT_FOUND",
                                                "Burst split rule not found"));
        recordCircuitSuccess(tenantId);
        return record;
    }

    public BurstSplitRuleRecord updateRule(
            PlatformAuthPrincipal principal, String id, UpdateBurstSplitRuleRequest req) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);

        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    422, "INVALID_VERSION", "expectedVersion >= 1 is required for updates");
        }

        BurstSplitRuleRecord current =
                repository
                        .findById(tenantId, requireId(id))
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "RULE_NOT_FOUND",
                                                "Burst split rule not found"));

        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409, "VERSION_CONFLICT", "Burst split rule version mismatch; reload and retry");
        }

        String ruleName =
                req.ruleName() == null ? current.ruleName() : validateRuleName(req.ruleName());
        String documentClass =
                req.documentClass() == null
                        ? current.documentClass()
                        : validateDocumentClass(req.documentClass());
        String splitTrigger =
                req.splitTrigger() == null
                        ? current.splitTrigger()
                        : validateSplitTrigger(req.splitTrigger());
        int maxPages =
                req.maxPagesPerBurst() == null
                        ? current.maxPagesPerBurst()
                        : validateMaxPagesPerBurst(req.maxPagesPerBurst());
        boolean extractVendorKey =
                req.extractVendorKey() == null
                        ? current.extractVendorKey()
                        : req.extractVendorKey();
        String status = req.status() == null ? current.status() : validateStatus(req.status());

        Instant now = clock.instant();
        long nextVersion = current.version() + 1L;
        String payloadSha =
                computePayloadSha256(
                        ruleName, documentClass, splitTrigger, maxPages, extractVendorKey, status);
        String splitHmac =
                computeSplitHmac(
                        tenantId,
                        current.id(),
                        ruleName,
                        documentClass,
                        splitTrigger,
                        maxPages,
                        status);

        BurstSplitRuleRecord updated =
                new BurstSplitRuleRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        ruleName,
                        documentClass,
                        splitTrigger,
                        maxPages,
                        extractVendorKey,
                        splitHmac,
                        status,
                        payloadSha,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        BurstSplitRuleRecord saved =
                repository
                        .updateWithOptimisticLock(updated, req.expectedVersion())
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                409,
                                                "VERSION_CONFLICT",
                                                "Concurrent update detected for burst split rule"));

        repository.recordUsage(
                new UsageEntry(
                        "usg-" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        saved.id(),
                        "UPDATE_RULE",
                        principal.principalId(),
                        saved.idempotencyKey(),
                        saved.maxPagesPerBurst(),
                        200,
                        R72BurstSplitModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        recordCircuitSuccess(tenantId);

        broadcastEvent(tenantId, buildEvent(tenantId, saved.id(), "UPDATED", saved));
        return saved;
    }

    public void deleteRule(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);

        boolean deleted = repository.deleteById(tenantId, requireId(id));
        if (!deleted) {
            throw new ApiErrorException(404, "RULE_NOT_FOUND", "Burst split rule not found");
        }
        recordCircuitSuccess(tenantId);
        broadcastEvent(tenantId, buildDeleteEvent(tenantId, id));
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);
        int safeLimit = limit == null ? 25 : Math.max(1, Math.min(limit, 100));
        UsageSummaryResponse summary = repository.summarizeUsage(tenantId, safeLimit);
        recordCircuitSuccess(tenantId);
        return summary;
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        enforceGuards(tenantId);
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(15).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        return emitter;
    }

    public String computeSplitHmac(
            String tenantId,
            String ruleId,
            String ruleName,
            String documentClass,
            String splitTrigger,
            int maxPagesPerBurst,
            String status) {
        String canonical =
                tenantId
                        + "|"
                        + ruleId
                        + "|"
                        + ruleName
                        + "|"
                        + documentClass
                        + "|"
                        + splitTrigger
                        + "|"
                        + maxPagesPerBurst
                        + "|"
                        + status;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            return HexFormat.of()
                    .formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Unable to compute HMAC-SHA256 split signature", ex);
        }
    }

    public void recordCircuitFailure(String tenantId) {
        Instant now = clock.instant();
        circuits.compute(
                tenantId,
                (key, current) -> {
                    CircuitState state = current == null ? new CircuitState() : current;
                    int count = state.failures.incrementAndGet();
                    if (count >= CIRCUIT_FAILURE_THRESHOLD) {
                        state.openUntil = now.plus(CIRCUIT_OPEN_DURATION);
                    }
                    return state;
                });
    }

    public void recordCircuitSuccess(String tenantId) {
        CircuitState state = circuits.get(tenantId);
        if (state != null) {
            state.failures.set(0);
            state.openUntil = null;
        }
    }

    private void enforceGuards(String tenantId) {
        Instant now = clock.instant();
        CircuitState circuit = circuits.get(tenantId);
        if (circuit != null && circuit.openUntil != null && now.isBefore(circuit.openUntil)) {
            throw new ApiErrorException(
                    503,
                    "CIRCUIT_OPEN",
                    "Burst splitter service circuit breaker is temporarily open",
                    true);
        }

        WindowCounter counter =
                rateWindows.compute(
                        tenantId,
                        (key, existing) -> {
                            if (existing == null
                                    || !now.isBefore(existing.windowStart.plus(rateLimitWindow))) {
                                return new WindowCounter(now, new AtomicInteger(1));
                            }
                            existing.count.incrementAndGet();
                            return existing;
                        });
        if (counter.count.get() > maxRequestsPerWindow) {
            throw new ApiErrorException(
                    429,
                    "RATE_LIMITED",
                    "Tenant rate limit exceeded for burst splitter endpoints",
                    true);
        }
    }

    private void broadcastEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String payload;
        try {
            payload = objectMapper.writeValueAsString(event);
        } catch (RuntimeException ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().id(event.id()).name(event.type()).data(payload));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    private CloudEventEnvelope buildEvent(
            String tenantId, String ruleId, String action, BurstSplitRuleRecord record) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("ruleId", record.id());
        data.put("ruleName", record.ruleName());
        data.put("documentClass", record.documentClass());
        data.put("splitTrigger", record.splitTrigger());
        data.put("maxPagesPerBurst", record.maxPagesPerBurst());
        data.put("status", record.status());
        data.put("version", record.version());
        return new CloudEventEnvelope(
                R72BurstSplitModels.CLOUDEVENT_SPECVERSION,
                "evt-" + UUID.randomUUID().toString().replace("-", ""),
                R72BurstSplitModels.CLOUDEVENT_SOURCE,
                R72BurstSplitModels.CLOUDEVENT_TYPE,
                ruleId,
                clock.instant().toString(),
                "application/json",
                tenantId,
                data);
    }

    private CloudEventEnvelope buildDeleteEvent(String tenantId, String ruleId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", "DELETED");
        data.put("ruleId", ruleId);
        return new CloudEventEnvelope(
                R72BurstSplitModels.CLOUDEVENT_SPECVERSION,
                "evt-" + UUID.randomUUID().toString().replace("-", ""),
                R72BurstSplitModels.CLOUDEVENT_SOURCE,
                R72BurstSplitModels.CLOUDEVENT_TYPE,
                ruleId,
                clock.instant().toString(),
                "application/json",
                tenantId,
                data);
    }

    private String computePayloadSha256(
            String ruleName,
            String documentClass,
            String splitTrigger,
            int maxPagesPerBurst,
            boolean extractVendorKey,
            String status) {
        String canonical =
                ruleName
                        + "|"
                        + documentClass
                        + "|"
                        + splitTrigger
                        + "|"
                        + maxPagesPerBurst
                        + "|"
                        + extractVendorKey
                        + "|"
                        + status;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String resolved =
                headerKey != null && !headerKey.isBlank()
                        ? headerKey.trim()
                        : bodyKey != null && !bodyKey.isBlank() ? bodyKey.trim() : null;
        if (resolved == null || resolved.length() > 128) {
            throw new ApiErrorException(
                    422,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key header or idempotencyKey field (<= 128 chars) is required");
        }
        return resolved;
    }

    private static String requireId(String id) {
        if (id == null || id.isBlank() || id.trim().length() > 64) {
            throw new ApiErrorException(422, "INVALID_ID", "Valid rule id is required");
        }
        return id.trim();
    }

    private static String validateRuleName(String ruleName) {
        if (ruleName == null || ruleName.isBlank() || ruleName.trim().length() > 200) {
            throw new ApiErrorException(
                    422, "INVALID_RULE_NAME", "ruleName is required and must be <= 200 chars");
        }
        return ruleName.trim();
    }

    private static String validateDocumentClass(String documentClass) {
        if (documentClass == null || documentClass.isBlank()) {
            throw new ApiErrorException(422, "INVALID_DOCUMENT_CLASS", "documentClass is required");
        }
        String normalized = documentClass.trim().toUpperCase(Locale.ROOT);
        if (!VALID_DOCUMENT_CLASSES.contains(normalized)) {
            throw new ApiErrorException(
                    422,
                    "INVALID_DOCUMENT_CLASS",
                    "documentClass must be one of INVOICE, CHECK_BATCH, REMITTANCE, STATEMENT");
        }
        return normalized;
    }

    private static String validateSplitTrigger(String splitTrigger) {
        if (splitTrigger == null || splitTrigger.isBlank()) {
            throw new ApiErrorException(422, "INVALID_SPLIT_TRIGGER", "splitTrigger is required");
        }
        String normalized = splitTrigger.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SPLIT_TRIGGERS.contains(normalized)) {
            throw new ApiErrorException(
                    422,
                    "INVALID_SPLIT_TRIGGER",
                    "splitTrigger must be one of BARCODE_QR, REGEX_ANCHOR, FIXED_PAGE_COUNT, MICR_LINE");
        }
        return normalized;
    }

    private static int validateMaxPagesPerBurst(Integer maxPages) {
        if (maxPages == null || maxPages < MIN_PAGES_PER_BURST || maxPages > MAX_PAGES_PER_BURST) {
            throw new ApiErrorException(
                    422,
                    "INVALID_MAX_PAGES",
                    "maxPagesPerBurst must be between 1 and 500 inclusive");
        }
        return maxPages;
    }

    private static String validateStatus(String status) {
        if (status == null || status.isBlank()) {
            throw new ApiErrorException(422, "INVALID_STATUS", "status is required");
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(normalized)) {
            throw new ApiErrorException(
                    422,
                    "INVALID_STATUS",
                    "status must be one of DRAFT, ACTIVE, COMPLETED, ARCHIVED");
        }
        return normalized;
    }

    private static final class WindowCounter {
        final Instant windowStart;
        final AtomicInteger count;

        WindowCounter(Instant windowStart, AtomicInteger count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }

    private static final class CircuitState {
        final AtomicInteger failures = new AtomicInteger(0);
        volatile Instant openUntil;
    }
}
