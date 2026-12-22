package stirling.software.SPDF.r40integration;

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
import stirling.software.SPDF.r40integration.R40IntegrationModels.ApiErrorException;
import stirling.software.SPDF.r40integration.R40IntegrationModels.CloudEventEnvelope;
import stirling.software.SPDF.r40integration.R40IntegrationModels.CreateIntegrationRequest;
import stirling.software.SPDF.r40integration.R40IntegrationModels.CreateIntegrationResult;
import stirling.software.SPDF.r40integration.R40IntegrationModels.ModuleEdge;
import stirling.software.SPDF.r40integration.R40IntegrationModels.PlatformIntegrationRecord;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UpdateIntegrationRequest;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UsageEntry;
import stirling.software.SPDF.r40integration.R40IntegrationModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for R43-F40 (Final Platform Integration) with Kahn DAG cycle detection & HMAC
 * attestation.
 */
@Service
public class R40IntegrationService {

    private static final Set<String> VALID_STAGES = Set.of("CANARY", "STAGED", "GLOBAL");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "VERIFYING", "PAUSED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R40IntegrationRepository repository;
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
    public R40IntegrationService(
            R40IntegrationRepository repository,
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

    public R40IntegrationService(
            R40IntegrationRepository repository,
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
                    "Platform integration HMAC secret must be at least 32 characters");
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
        return "ephemeral-r40int-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateIntegrationResult createManifest(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateIntegrationRequest req) {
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

        String manifestName = requireNonBlank(req.manifestName(), "manifestName", 160);
        String rolloutStage = validateStage(req.rolloutStage());
        int quorum = validateQuorum(req.healthQuorumPct());
        List<String> nodes = validateNodes(req.moduleNodes());
        List<ModuleEdge> edges = validateDagAcyclic(nodes, req.moduleEdges());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String payloadSha =
                sha256Hex(canonicalize(manifestName, rolloutStage, quorum, nodes, edges, status));

        Optional<PlatformIntegrationRecord> existing =
                repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            PlatformIntegrationRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            return new CreateIntegrationResult(
                    prior, true, buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior));
        }

        Instant now = clock.instant();
        String id = "pint_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String attestationHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        PlatformIntegrationRecord record =
                new PlatformIntegrationRecord(
                        id,
                        tenantId,
                        idemKey,
                        manifestName,
                        rolloutStage,
                        quorum,
                        nodes,
                        edges,
                        attestationHmac,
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
                            quorum,
                            201,
                            R40IntegrationModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateIntegrationResult(record, false, event);
    }

    public List<PlatformIntegrationRecord> listManifests(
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

    public PlatformIntegrationRecord getManifest(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404,
                                        "NOT_FOUND",
                                        "Platform integration manifest not found: " + id));
    }

    public PlatformIntegrationRecord updateManifest(
            PlatformAuthPrincipal principal, String id, UpdateIntegrationRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        PlatformIntegrationRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Platform integration manifest not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String manifestName =
                req.manifestName() != null
                        ? requireNonBlank(req.manifestName(), "manifestName", 160)
                        : current.manifestName();
        String stage =
                req.rolloutStage() != null
                        ? validateStage(req.rolloutStage())
                        : current.rolloutStage();
        int quorum =
                req.healthQuorumPct() != null
                        ? validateQuorum(req.healthQuorumPct())
                        : current.healthQuorumPct();
        List<String> nodes =
                req.moduleNodes() != null
                        ? validateNodes(req.moduleNodes())
                        : current.moduleNodes();
        List<ModuleEdge> edges =
                req.moduleEdges() != null
                        ? validateDagAcyclic(nodes, req.moduleEdges())
                        : current.moduleEdges();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(canonicalize(manifestName, stage, quorum, nodes, edges, status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        PlatformIntegrationRecord updated =
                new PlatformIntegrationRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        manifestName,
                        stage,
                        quorum,
                        nodes,
                        edges,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        PlatformIntegrationRecord saved =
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
                        quorum,
                        200,
                        R40IntegrationModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteManifest(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (!repository.deleteById(tenantId, id)) {
            throw new ApiErrorException(
                    404, "NOT_FOUND", "Platform integration manifest not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R40IntegrationModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R40IntegrationModels.CLOUDEVENT_SOURCE,
                        R40IntegrationModels.CLOUDEVENT_TYPE,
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
                            "Platform integration circuit breaker open for tenant",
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

    static List<ModuleEdge> validateDagAcyclic(List<String> nodes, List<ModuleEdge> edges) {
        if (edges == null || edges.isEmpty()) {
            return List.of();
        }
        Set<String> nodeSet = new HashSet<>(nodes);
        Map<String, List<String>> adj = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (String n : nodeSet) {
            adj.put(n, new ArrayList<>());
            inDegree.put(n, 0);
        }
        List<ModuleEdge> normalized = new ArrayList<>();
        for (ModuleEdge edge : edges) {
            if (edge == null || edge.fromModule() == null || edge.toModule() == null) {
                throw new ApiErrorException(
                        400, "INVALID_MODULE_EDGE", "Module edge endpoints must be non-null");
            }
            String from = edge.fromModule().trim().toUpperCase();
            String to = edge.toModule().trim().toUpperCase();
            if (!nodeSet.contains(from) || !nodeSet.contains(to)) {
                throw new ApiErrorException(
                        400,
                        "UNKNOWN_MODULE_NODE",
                        "Module edge references unknown node: " + from + " -> " + to);
            }
            if (from.equals(to)) {
                throw new ApiErrorException(
                        400, "DAG_CYCLE_DETECTED", "Self-loop on module: " + from);
            }
            adj.get(from).add(to);
            inDegree.put(to, inDegree.get(to) + 1);
            normalized.add(new ModuleEdge(from, to));
        }
        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) {
                queue.add(e.getKey());
            }
        }
        int visited = 0;
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            visited++;
            for (String next : adj.get(cur)) {
                int deg = inDegree.get(next) - 1;
                inDegree.put(next, deg);
                if (deg == 0) {
                    queue.add(next);
                }
            }
        }
        if (visited != nodeSet.size()) {
            throw new ApiErrorException(
                    400,
                    "DAG_CYCLE_DETECTED",
                    "Platform integration module DAG contains a cycle (Kahn validation failed)");
        }
        return List.copyOf(normalized);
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

    private static List<String> validateNodes(List<String> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            throw new ApiErrorException(
                    422, "INVALID_MODULE_NODES", "At least one module node is required");
        }
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String n : nodes) {
            if (n == null || !n.trim().matches("^[A-Za-z0-9_-]{2,64}$")) {
                throw new ApiErrorException(
                        422, "INVALID_MODULE_NODE", "Invalid module node identifier: " + n);
            }
            String norm = n.trim().toUpperCase();
            if (seen.add(norm)) {
                out.add(norm);
            }
        }
        return List.copyOf(out);
    }

    private static String validateStage(String stage) {
        if (stage == null || !VALID_STAGES.contains(stage.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422, "INVALID_ROLLOUT_STAGE", "rolloutStage must be CANARY, STAGED, or GLOBAL");
        }
        return stage.trim().toUpperCase();
    }

    private static int validateQuorum(Integer quorum) {
        if (quorum == null || quorum < 50 || quorum > 100) {
            throw new ApiErrorException(
                    422, "INVALID_HEALTH_QUORUM", "healthQuorumPct must be between 50 and 100");
        }
        return quorum;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be ACTIVE, VERIFYING, or PAUSED");
        }
        return norm;
    }

    private String canonicalize(
            String manifestName,
            String stage,
            int quorum,
            List<String> nodes,
            List<ModuleEdge> edges,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("manifestName", manifestName);
        m.put("rolloutStage", stage);
        m.put("healthQuorumPct", quorum);
        m.put("moduleNodes", nodes);
        m.put("moduleEdges", edges);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, PlatformIntegrationRecord rec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", rec.id());
        data.put("rolloutStage", rec.rolloutStage());
        data.put("healthQuorumPct", rec.healthQuorumPct());
        data.put("version", rec.version());
        return new CloudEventEnvelope(
                R40IntegrationModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R40IntegrationModels.CLOUDEVENT_SOURCE,
                R40IntegrationModels.CLOUDEVENT_TYPE,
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
