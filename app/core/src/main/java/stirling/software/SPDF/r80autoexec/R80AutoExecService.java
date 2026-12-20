package stirling.software.SPDF.r80autoexec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.ApiErrorException;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.AutoNlPlanRecord;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.CloudEventEnvelope;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.CreateAutoNlPlanRequest;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.CreateAutoNlPlanResult;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.UpdateAutoNlPlanRequest;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.UsageEntry;
import stirling.software.SPDF.r80autoexec.R80AutoExecModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/** Domain service for R43-F80 (Autonomous Natural-Language AI Execution with Kahn DAG check). */
@Service
public class R80AutoExecService {

    private static final Set<String> VALID_MODES = Set.of("DRY_RUN", "SUPERVISED", "AUTONOMOUS");
    private static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "VALIDATED", "EXECUTED", "FAILED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R80AutoExecRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacKeyBytes;
    private final int rateLimitCapacity;
    private final Duration rateLimitWindow;

    private final Map<String, Deque<Instant>> failureWindows = new ConcurrentHashMap<>();
    private final Map<String, TokenBucket> rateBuckets = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> sseEmitters =
            new ConcurrentHashMap<>();

    @Autowired
    public R80AutoExecService(
            R80AutoExecRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.auth.token-secret:}") String configuredSecret) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                resolveSecret(configuredSecret),
                60,
                Duration.ofMinutes(1));
    }

    public R80AutoExecService(
            R80AutoExecRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            String hmacSecret,
            int rateLimitCapacity,
            Duration rateLimitWindow) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacSecret == null || hmacSecret.length() < 32) {
            throw new IllegalArgumentException(
                    "Auto NL execution HMAC secret must be at least 32 characters");
        }
        this.hmacKeyBytes = hmacSecret.getBytes(StandardCharsets.UTF_8);
        this.rateLimitCapacity = Math.max(1, rateLimitCapacity);
        this.rateLimitWindow = Objects.requireNonNull(rateLimitWindow, "rateLimitWindow required");
    }

    private static String resolveSecret(String configuredSecret) {
        if (configuredSecret != null && configuredSecret.length() >= 32) {
            return configuredSecret;
        }
        String env = System.getenv("STIRLING_PLATFORM_TOKEN_SECRET");
        if (env != null && env.length() >= 32) {
            return env;
        }
        return "ephemeral-r80nlx-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    /** Validates that the execution graph is a DAG using Kahn's topological sort algorithm. */
    public List<String> validateAcyclicDag(List<String> nodes, List<List<String>> edges) {
        if (nodes == null || nodes.isEmpty()) {
            throw new ApiErrorException(400, "INVALID_DAG", "At least one DAG node is required");
        }
        Set<String> nodeSet = new HashSet<>();
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (String n : nodes) {
            if (n == null || n.isBlank()) {
                throw new ApiErrorException(400, "INVALID_DAG", "DAG node IDs must be non-blank");
            }
            String trimmed = n.trim();
            if (!nodeSet.add(trimmed)) {
                throw new ApiErrorException(400, "INVALID_DAG", "Duplicate DAG node: " + trimmed);
            }
            inDegree.put(trimmed, 0);
            adj.put(trimmed, new ArrayList<>());
        }
        if (edges != null) {
            for (List<String> e : edges) {
                if (e == null || e.size() != 2) {
                    throw new ApiErrorException(
                            400, "INVALID_DAG", "Each DAG edge must contain [from, to]");
                }
                String from = e.get(0) == null ? "" : e.get(0).trim();
                String to = e.get(1) == null ? "" : e.get(1).trim();
                if (!nodeSet.contains(from) || !nodeSet.contains(to)) {
                    throw new ApiErrorException(
                            400, "INVALID_DAG", "DAG edge references unknown node");
                }
                adj.get(from).add(to);
                inDegree.put(to, inDegree.get(to) + 1);
            }
        }
        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.addLast(entry.getKey());
            }
        }
        List<String> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            String cur = queue.pollFirst();
            order.add(cur);
            for (String next : adj.get(cur)) {
                int deg = inDegree.get(next) - 1;
                inDegree.put(next, deg);
                if (deg == 0) {
                    queue.addLast(next);
                }
            }
        }
        if (order.size() != nodeSet.size()) {
            throw new ApiErrorException(
                    400, "DAG_CYCLE_DETECTED", "Execution graph contains a cycle");
        }
        return order;
    }

    public CreateAutoNlPlanResult createPlan(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateAutoNlPlanRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null) {
            throw new ApiErrorException(400, "INVALID_REQUEST", "Request body is required");
        }

        String idemKey =
                headerIdemKey != null && !headerIdemKey.isBlank()
                        ? headerIdemKey.trim()
                        : (req.idempotencyKey() == null ? "" : req.idempotencyKey().trim());
        if (idemKey.isBlank() || idemKey.length() > 128) {
            throw new ApiErrorException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key is required (1..128 chars)");
        }

        String name = requireNonBlank(req.planName(), "planName", 200);
        String prompt = requireNonBlank(req.nlPrompt(), "nlPrompt", 1024);
        String mode = validateMode(req.executionMode());
        List<String> nodes = req.dagNodes();
        List<List<String>> edges = req.dagEdges() == null ? List.of() : req.dagEdges();
        validateAcyclicDag(nodes, edges);
        boolean requireApproval = req.requireHumanApproval() == null || req.requireHumanApproval();
        String status =
                req.status() == null || req.status().isBlank()
                        ? "VALIDATED"
                        : validateStatus(req.status());

        String payloadSha =
                sha256Hex(canonicalize(name, prompt, mode, nodes, edges, requireApproval, status));

        Optional<AutoNlPlanRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            AutoNlPlanRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateAutoNlPlanResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "nlx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String hmac = hmacSha256Hex(tenantId + ":" + id + ":" + mode + ":" + payloadSha);

        AutoNlPlanRecord record =
                new AutoNlPlanRecord(
                        id,
                        tenantId,
                        idemKey,
                        name,
                        prompt,
                        mode,
                        nodes,
                        edges,
                        requireApproval,
                        hmac,
                        status,
                        payloadSha,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        try {
            repository.insert(record);
            repository.recordUsage(
                    new UsageEntry(
                            "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                            tenantId,
                            id,
                            "CREATE",
                            principal.principalId(),
                            idemKey,
                            nodes.size(),
                            201,
                            R80AutoExecModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateAutoNlPlanResult(record, false, event);
    }

    public List<AutoNlPlanRecord> listPlans(
            PlatformAuthPrincipal principal, String status, Integer limit, Integer offset) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        int safeLimit = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        if (status != null && !status.isBlank()) {
            validateStatus(status);
        }
        return repository.listByTenant(tenantId, status, safeLimit, safeOffset);
    }

    public AutoNlPlanRecord getPlan(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "Auto NL plan not found: " + id));
    }

    public AutoNlPlanRecord updatePlan(
            PlatformAuthPrincipal principal, String id, UpdateAutoNlPlanRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        AutoNlPlanRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404, "NOT_FOUND", "Auto NL plan not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String name =
                req.planName() != null
                        ? requireNonBlank(req.planName(), "planName", 200)
                        : current.planName();
        String prompt =
                req.nlPrompt() != null
                        ? requireNonBlank(req.nlPrompt(), "nlPrompt", 1024)
                        : current.nlPrompt();
        boolean requireApproval =
                req.requireHumanApproval() != null
                        ? req.requireHumanApproval()
                        : current.requireHumanApproval();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalize(
                                name,
                                prompt,
                                current.executionMode(),
                                current.dagNodes(),
                                current.dagEdges(),
                                requireApproval,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(
                        tenantId + ":" + id + ":" + current.executionMode() + ":" + payloadSha);

        AutoNlPlanRecord updated =
                new AutoNlPlanRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        name,
                        prompt,
                        current.executionMode(),
                        current.dagNodes(),
                        current.dagEdges(),
                        requireApproval,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        AutoNlPlanRecord saved =
                repository
                        .updateWithOptimisticLock(updated, req.expectedVersion())
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                409,
                                                "OPTIMISTIC_LOCK_CONFLICT",
                                                "Concurrent update detected"));

        repository.recordUsage(
                new UsageEntry(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        tenantId,
                        id,
                        "UPDATE",
                        principal.principalId(),
                        null,
                        current.dagNodes().size(),
                        200,
                        R80AutoExecModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deletePlan(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "Auto NL plan not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R80AutoExecModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R80AutoExecModels.CLOUDEVENT_SOURCE,
                        R80AutoExecModels.CLOUDEVENT_TYPE,
                        id,
                        clock.instant().toString(),
                        "application/json",
                        tenantId,
                        Map.of("action", "DELETED", "id", id)));
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository.summarizeUsage(
                tenantId, limit == null ? 25 : Math.max(1, Math.min(limit, 100)));
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(60_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(e -> list.remove(emitter));
        return emitter;
    }

    public void recordCircuitFailure(String tenantId) {
        Deque<Instant> window = failureWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        Instant now = clock.instant();
        synchronized (window) {
            pruneWindow(window, now);
            window.addLast(now);
        }
    }

    private void checkCircuitAndRateLimit(String tenantId) {
        Deque<Instant> window = failureWindows.get(tenantId);
        Instant now = clock.instant();
        if (window != null) {
            synchronized (window) {
                pruneWindow(window, now);
                if (window.size() >= CIRCUIT_FAILURE_THRESHOLD) {
                    throw new ApiErrorException(
                            503,
                            "CIRCUIT_BREAKER_OPEN",
                            "Auto NL execution circuit breaker open for tenant",
                            true);
                }
            }
        }
        TokenBucket bucket =
                rateBuckets.computeIfAbsent(
                        tenantId, k -> new TokenBucket(rateLimitCapacity, rateLimitWindow, now));
        if (!bucket.tryConsume(now)) {
            throw new ApiErrorException(
                    429, "RATE_LIMIT_EXCEEDED", "Adaptive token-bucket rate limit exceeded", true);
        }
    }

    private static void pruneWindow(Deque<Instant> window, Instant now) {
        Instant cutoff = now.minus(CIRCUIT_WINDOW);
        while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
            window.pollFirst();
        }
    }

    private static String requireNonBlank(String val, String field, int maxLen) {
        if (val == null || val.isBlank() || val.trim().length() > maxLen) {
            throw new ApiErrorException(
                    400,
                    "INVALID_" + field.toUpperCase(),
                    field + " is required (1.." + maxLen + ")");
        }
        return val.trim();
    }

    private static String validateMode(String mode) {
        if (mode == null || !VALID_MODES.contains(mode.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_EXECUTION_MODE",
                    "executionMode must be DRY_RUN, SUPERVISED, or AUTONOMOUS");
        }
        return mode.trim().toUpperCase();
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be DRAFT, VALIDATED, EXECUTED, or FAILED");
        }
        return norm;
    }

    private String canonicalize(
            String name,
            String prompt,
            String mode,
            List<String> nodes,
            List<List<String>> edges,
            boolean requireApproval,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("planName", name);
        m.put("nlPrompt", prompt);
        m.put("executionMode", mode);
        m.put("dagNodes", nodes);
        m.put("dagEdges", edges);
        m.put("requireHumanApproval", requireApproval);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, AutoNlPlanRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("executionMode", rec.executionMode());
        data.put("status", rec.status());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R80AutoExecModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R80AutoExecModels.CLOUDEVENT_SOURCE,
                R80AutoExecModels.CLOUDEVENT_TYPE,
                id,
                clock.instant().toString(),
                "application/json",
                tenantId,
                data);
    }

    private void broadcastEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> list = sseEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("cloudevent").data(event));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static final class TokenBucket {
        private final int capacity;
        private final Duration window;
        private double tokens;
        private Instant lastRefill;

        private TokenBucket(int capacity, Duration window, Instant now) {
            this.capacity = capacity;
            this.window = window;
            this.tokens = capacity;
            this.lastRefill = now;
        }

        synchronized boolean tryConsume(Instant now) {
            long elapsedMs = Math.max(0L, Duration.between(lastRefill, now).toMillis());
            if (elapsedMs > 0 && window.toMillis() > 0) {
                double refill = (elapsedMs / (double) window.toMillis()) * capacity;
                tokens = Math.min(capacity, tokens + refill);
                lastRefill = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
