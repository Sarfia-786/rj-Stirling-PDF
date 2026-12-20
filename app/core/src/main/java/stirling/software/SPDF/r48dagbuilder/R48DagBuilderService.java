package stirling.software.SPDF.r48dagbuilder;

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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.ApiErrorException;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.CloudEventEnvelope;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.CreatePipelineDagRequest;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.CreatePipelineDagResult;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.PipelineDagRecord;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.PipelineEdge;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UpdatePipelineDagRequest;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UsageEntry;
import stirling.software.SPDF.r48dagbuilder.R48DagBuilderModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for R43-F48 (Visual PDF Pipeline DAG Builder) with Kahn's topological sort cycle
 * validation and HMAC-SHA256 manifest signing.
 */
@Service
public class R48DagBuilderService {

    private static final Set<String> VALID_MODES = Set.of("SYNC", "ASYNC_WORKER", "STREAMING");
    private static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "ACTIVE", "PAUSED", "ARCHIVED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R48DagBuilderRepository repository;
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
    public R48DagBuilderService(
            R48DagBuilderRepository repository,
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

    public R48DagBuilderService(
            R48DagBuilderRepository repository,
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
                    "Pipeline DAG manifest HMAC secret must be at least 32 characters");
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
        return "ephemeral-r48dag-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreatePipelineDagResult createPipelineDag(
            PlatformAuthPrincipal principal, String headerIdemKey, CreatePipelineDagRequest req) {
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

        String name = requireNonBlank(req.pipelineName(), "pipelineName", 200);
        String mode = validateMode(req.executionMode());
        int concurrency = validateConcurrency(req.maxConcurrency());
        List<String> nodes = normalizeNodes(req.stepNodes());
        List<PipelineEdge> edges = normalizeEdges(req.stepEdges());
        List<String> topoOrder = validateKahnDag(nodes, edges);
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String payloadSha = sha256Hex(canonicalize(name, mode, concurrency, nodes, edges, status));

        Optional<PipelineDagRecord> existing = repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            PipelineDagRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreatePipelineDagResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "dag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String manifestHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        PipelineDagRecord record =
                new PipelineDagRecord(
                        id,
                        tenantId,
                        idemKey,
                        name,
                        mode,
                        concurrency,
                        nodes,
                        edges,
                        topoOrder,
                        manifestHmac,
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
                            R48DagBuilderModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreatePipelineDagResult(record, false, event);
    }

    public List<PipelineDagRecord> listPipelineDags(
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

    public PipelineDagRecord getPipelineDag(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "NOT_FOUND", "Pipeline DAG not found: " + id));
    }

    public PipelineDagRecord updatePipelineDag(
            PlatformAuthPrincipal principal, String id, UpdatePipelineDagRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        PipelineDagRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404, "NOT_FOUND", "Pipeline DAG not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String name =
                req.pipelineName() != null
                        ? requireNonBlank(req.pipelineName(), "pipelineName", 200)
                        : current.pipelineName();
        String mode =
                req.executionMode() != null
                        ? validateMode(req.executionMode())
                        : current.executionMode();
        int concurrency =
                req.maxConcurrency() != null
                        ? validateConcurrency(req.maxConcurrency())
                        : current.maxConcurrency();
        List<String> nodes =
                req.stepNodes() != null ? normalizeNodes(req.stepNodes()) : current.stepNodes();
        List<PipelineEdge> edges =
                req.stepEdges() != null ? normalizeEdges(req.stepEdges()) : current.stepEdges();
        List<String> topoOrder = validateKahnDag(nodes, edges);
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha = sha256Hex(canonicalize(name, mode, concurrency, nodes, edges, status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        PipelineDagRecord updated =
                new PipelineDagRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        name,
                        mode,
                        concurrency,
                        nodes,
                        edges,
                        topoOrder,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        PipelineDagRecord saved =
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
                        nodes.size(),
                        200,
                        R48DagBuilderModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deletePipelineDag(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(404, "NOT_FOUND", "Pipeline DAG not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R48DagBuilderModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R48DagBuilderModels.CLOUDEVENT_SOURCE,
                        R48DagBuilderModels.CLOUDEVENT_TYPE,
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

    /** Kahn's topological sort algorithm: rejects cycles and unknown nodes with HTTP 400. */
    public static List<String> validateKahnDag(List<String> nodes, List<PipelineEdge> edges) {
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> adj = new LinkedHashMap<>();
        for (String n : nodes) {
            inDegree.put(n, 0);
            adj.put(n, new ArrayList<>());
        }
        for (PipelineEdge edge : edges) {
            if (!inDegree.containsKey(edge.fromStep()) || !inDegree.containsKey(edge.toStep())) {
                throw new ApiErrorException(
                        400,
                        "INVALID_DAG_EDGE",
                        "Pipeline edge references unknown step: "
                                + edge.fromStep()
                                + " -> "
                                + edge.toStep());
            }
            adj.get(edge.fromStep()).add(edge.toStep());
            inDegree.put(edge.toStep(), inDegree.get(edge.toStep()) + 1);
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
            for (String nxt : adj.get(cur)) {
                int rem = inDegree.get(nxt) - 1;
                inDegree.put(nxt, rem);
                if (rem == 0) {
                    queue.addLast(nxt);
                }
            }
        }
        if (order.size() != nodes.size()) {
            throw new ApiErrorException(
                    400, "DAG_CYCLE_DETECTED", "Pipeline step dependency graph contains a cycle");
        }
        return List.copyOf(order);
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
                            "Pipeline DAG circuit breaker open for tenant",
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
                    "executionMode must be SYNC, ASYNC_WORKER, or STREAMING");
        }
        return mode.trim().toUpperCase();
    }

    private static int validateConcurrency(Integer conc) {
        if (conc == null || conc < 1 || conc > 64) {
            throw new ApiErrorException(
                    422, "INVALID_MAX_CONCURRENCY", "maxConcurrency must be between 1 and 64");
        }
        return conc;
    }

    private static List<String> normalizeNodes(List<String> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            throw new ApiErrorException(
                    422, "INVALID_STEP_NODES", "At least one pipeline step node is required");
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String n : nodes) {
            if (n != null && !n.isBlank()) {
                dedup.add(n.trim());
            }
        }
        if (dedup.isEmpty()) {
            throw new ApiErrorException(
                    422, "INVALID_STEP_NODES", "At least one non-blank step node is required");
        }
        return List.copyOf(dedup);
    }

    private static List<PipelineEdge> normalizeEdges(List<PipelineEdge> edges) {
        if (edges == null) {
            return List.of();
        }
        List<PipelineEdge> out = new ArrayList<>();
        for (PipelineEdge e : edges) {
            if (e != null && e.fromStep() != null && e.toStep() != null) {
                out.add(new PipelineEdge(e.fromStep().trim(), e.toStep().trim()));
            }
        }
        return List.copyOf(out);
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be DRAFT, ACTIVE, PAUSED, or ARCHIVED");
        }
        return norm;
    }

    private String canonicalize(
            String name,
            String mode,
            int concurrency,
            List<String> nodes,
            List<PipelineEdge> edges,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pipelineName", name);
        m.put("executionMode", mode);
        m.put("maxConcurrency", concurrency);
        m.put("stepNodes", nodes);
        m.put("stepEdges", edges);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, PipelineDagRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("executionMode", rec.executionMode());
        data.put("stepCount", rec.stepNodes().size());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R48DagBuilderModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R48DagBuilderModels.CLOUDEVENT_SOURCE,
                R48DagBuilderModels.CLOUDEVENT_TYPE,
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
