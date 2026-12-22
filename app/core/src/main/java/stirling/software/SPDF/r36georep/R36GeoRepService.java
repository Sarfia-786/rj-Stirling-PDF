package stirling.software.SPDF.r36georep;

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
import stirling.software.SPDF.r36georep.R36GeoRepModels.ApiErrorException;
import stirling.software.SPDF.r36georep.R36GeoRepModels.CloudEventEnvelope;
import stirling.software.SPDF.r36georep.R36GeoRepModels.CreateGeoRepRequest;
import stirling.software.SPDF.r36georep.R36GeoRepModels.CreateGeoRepResult;
import stirling.software.SPDF.r36georep.R36GeoRepModels.DagEdge;
import stirling.software.SPDF.r36georep.R36GeoRepModels.GeoReplicationRecord;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UpdateGeoRepRequest;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UsageEntry;
import stirling.software.SPDF.r36georep.R36GeoRepModels.UsageSummaryResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for R43-F36 (Active-Active Multi-Region Geo-Replication). Enforces Kahn's DAG
 * cycle validation, HMAC-SHA256 checkpoint sealing, constant-time verification, per-tenant circuit
 * breaker (5 failures / 30s), adaptive token-bucket rate limiting, idempotency deduplication,
 * optimistic locking, immutable usage ledger, and CloudEvents 1.0 SSE streaming.
 */
@Service
public class R36GeoRepService {

    private static final Set<String> VALID_CONFLICT_MODES =
            Set.of("LWW", "CRDT_MERGE", "PRIMARY_WINS");
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "PAUSED", "DEGRADED");
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final Duration CIRCUIT_WINDOW = Duration.ofSeconds(30);

    private final R36GeoRepRepository repository;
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
    public R36GeoRepService(
            R36GeoRepRepository repository,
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

    public R36GeoRepService(
            R36GeoRepRepository repository,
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
                    "Geo-replication HMAC secret must be at least 32 characters");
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
        return "ephemeral-georep-" + UUID.randomUUID() + "-" + UUID.randomUUID();
    }

    public CreateGeoRepResult createTopology(
            PlatformAuthPrincipal principal, String headerIdemKey, CreateGeoRepRequest req) {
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

        String topologyName = requireNonBlank(req.topologyName(), "topologyName", 160);
        String primaryRegion = validateRegion(req.primaryRegion(), "primaryRegion");
        List<String> replicaRegions = validateReplicas(req.replicaRegions(), primaryRegion);
        List<DagEdge> dagEdges = validateDagAcyclic(primaryRegion, replicaRegions, req.dagEdges());
        String conflictMode = validateConflictMode(req.conflictResolution());
        int rpoSeconds = validateRpo(req.rpoSeconds());
        String status =
                req.status() == null || req.status().isBlank()
                        ? "ACTIVE"
                        : validateStatus(req.status());

        String canonicalPayload =
                canonicalizePayload(
                        topologyName,
                        primaryRegion,
                        replicaRegions,
                        dagEdges,
                        conflictMode,
                        rpoSeconds,
                        status);
        String payloadSha = sha256Hex(canonicalPayload);

        Optional<GeoReplicationRecord> existing =
                repository.findByIdempotencyKey(tenantId, idemKey);
        if (existing.isPresent()) {
            GeoReplicationRecord prior = existing.get();
            if (!constantTimeEquals(prior.payloadSha256(), payloadSha)) {
                throw new ApiErrorException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload");
            }
            CloudEventEnvelope replayEvent =
                    buildCloudEvent(tenantId, prior.id(), "REPLAYED", prior);
            return new CreateGeoRepResult(prior, true, replayEvent);
        }

        Instant now = clock.instant();
        String id = "georep_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String checkpointHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());
        GeoReplicationRecord record =
                new GeoReplicationRecord(
                        id,
                        tenantId,
                        idemKey,
                        topologyName,
                        primaryRegion,
                        replicaRegions,
                        dagEdges,
                        conflictMode,
                        rpoSeconds,
                        checkpointHmac,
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
                            rpoSeconds,
                            201,
                            R36GeoRepModels.CLOUDEVENT_TYPE,
                            principal.correlationId(),
                            now));
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CloudEventEnvelope event = buildCloudEvent(tenantId, id, "CREATED", record);
        broadcastEvent(tenantId, event);
        return new CreateGeoRepResult(record, false, event);
    }

    public List<GeoReplicationRecord> listTopologies(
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

    public GeoReplicationRecord getTopology(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        return repository
                .findById(tenantId, id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404,
                                        "NOT_FOUND",
                                        "Geo-replication topology not found: " + id));
    }

    public GeoReplicationRecord updateTopology(
            PlatformAuthPrincipal principal, String id, UpdateGeoRepRequest req) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        if (req == null || req.expectedVersion() == null || req.expectedVersion() < 1) {
            throw new ApiErrorException(
                    400, "EXPECTED_VERSION_REQUIRED", "expectedVersion >= 1 is required");
        }
        GeoReplicationRecord current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "NOT_FOUND",
                                                "Geo-replication topology not found: " + id));
        if (current.version() != req.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Stale version " + req.expectedVersion() + "; current is " + current.version());
        }

        String topologyName =
                req.topologyName() != null
                        ? requireNonBlank(req.topologyName(), "topologyName", 160)
                        : current.topologyName();
        List<String> replicas =
                req.replicaRegions() != null
                        ? validateReplicas(req.replicaRegions(), current.primaryRegion())
                        : current.replicaRegions();
        List<DagEdge> edges =
                req.dagEdges() != null
                        ? validateDagAcyclic(current.primaryRegion(), replicas, req.dagEdges())
                        : current.dagEdges();
        String conflict =
                req.conflictResolution() != null
                        ? validateConflictMode(req.conflictResolution())
                        : current.conflictResolution();
        int rpo = req.rpoSeconds() != null ? validateRpo(req.rpoSeconds()) : current.rpoSeconds();
        String status = req.status() != null ? validateStatus(req.status()) : current.status();

        String payloadSha =
                sha256Hex(
                        canonicalizePayload(
                                topologyName,
                                current.primaryRegion(),
                                replicas,
                                edges,
                                conflict,
                                rpo,
                                status));
        Instant now = clock.instant();
        String newHmac =
                hmacSha256Hex(tenantId + ":" + id + ":" + payloadSha + ":" + now.toEpochMilli());

        GeoReplicationRecord updated =
                new GeoReplicationRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        topologyName,
                        current.primaryRegion(),
                        replicas,
                        edges,
                        conflict,
                        rpo,
                        newHmac,
                        status,
                        payloadSha,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        GeoReplicationRecord saved =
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
                        rpo,
                        200,
                        R36GeoRepModels.CLOUDEVENT_TYPE,
                        principal.correlationId(),
                        now));
        broadcastEvent(tenantId, buildCloudEvent(tenantId, id, "UPDATED", saved));
        return saved;
    }

    public void deleteTopology(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        boolean deleted = repository.deleteById(tenantId, id);
        if (!deleted) {
            throw new ApiErrorException(
                    404, "NOT_FOUND", "Geo-replication topology not found: " + id);
        }
        broadcastEvent(
                tenantId,
                new CloudEventEnvelope(
                        R36GeoRepModels.CLOUDEVENT_SPECVERSION,
                        UUID.randomUUID().toString(),
                        R36GeoRepModels.CLOUDEVENT_SOURCE,
                        R36GeoRepModels.CLOUDEVENT_TYPE,
                        id,
                        clock.instant().toString(),
                        "application/json",
                        tenantId,
                        Map.of("action", "DELETED", "id", id)));
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        String tenantId = principal.tenantId();
        checkCircuitAndRateLimit(tenantId);
        int safeLimit = limit == null ? 25 : Math.max(1, Math.min(limit, 100));
        return repository.summarizeUsage(tenantId, safeLimit);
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

    /** Exposed for deterministic circuit-breaker testing & resilience telemetry. */
    public void recordCircuitFailure(String tenantId) {
        Deque<Instant> window = failureWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        Instant now = clock.instant();
        synchronized (window) {
            pruneWindow(window, now);
            window.addLast(now);
        }
    }

    public boolean verifyCheckpointHmac(String payload, String expectedHex) {
        return constantTimeEquals(hmacSha256Hex(payload), expectedHex);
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
                            "Geo-replication circuit breaker open for tenant",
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

    /** Kahn's topological sort cycle detection across region replication DAG. */
    static List<DagEdge> validateDagAcyclic(
            String primaryRegion, List<String> replicaRegions, List<DagEdge> edges) {
        if (edges == null || edges.isEmpty()) {
            return List.of();
        }
        Set<String> nodes = new HashSet<>();
        nodes.add(primaryRegion);
        nodes.addAll(replicaRegions);

        Map<String, List<String>> adj = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (String n : nodes) {
            adj.put(n, new ArrayList<>());
            inDegree.put(n, 0);
        }

        List<DagEdge> normalized = new ArrayList<>();
        for (DagEdge edge : edges) {
            if (edge == null || edge.fromRegion() == null || edge.toRegion() == null) {
                throw new ApiErrorException(
                        400, "INVALID_DAG_EDGE", "DAG edge endpoints must be non-null");
            }
            String from = edge.fromRegion().trim().toLowerCase();
            String to = edge.toRegion().trim().toLowerCase();
            if (!nodes.contains(from) || !nodes.contains(to)) {
                throw new ApiErrorException(
                        400,
                        "UNKNOWN_DAG_REGION",
                        "DAG edge references region not in topology: " + from + " -> " + to);
            }
            if (from.equals(to)) {
                throw new ApiErrorException(
                        400, "DAG_CYCLE_DETECTED", "Self-loop detected on region: " + from);
            }
            adj.get(from).add(to);
            inDegree.put(to, inDegree.get(to) + 1);
            normalized.add(new DagEdge(from, to));
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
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
        if (visited != nodes.size()) {
            throw new ApiErrorException(
                    400,
                    "DAG_CYCLE_DETECTED",
                    "Replication topology DAG contains a cycle (Kahn validation failed)");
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

    private static String validateRegion(String region, String field) {
        if (region == null || !region.trim().matches("^[a-z]{2}-[a-z]+-\\d+$")) {
            throw new ApiErrorException(
                    422,
                    "INVALID_REGION",
                    field + " must match cloud region format (e.g. us-east-1)");
        }
        return region.trim().toLowerCase();
    }

    private static List<String> validateReplicas(List<String> replicas, String primaryRegion) {
        if (replicas == null || replicas.isEmpty()) {
            throw new ApiErrorException(
                    422, "INVALID_REPLICAS", "At least one replica region is required");
        }
        List<String> cleaned = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String r : replicas) {
            String norm = validateRegion(r, "replicaRegion");
            if (norm.equals(primaryRegion)) {
                throw new ApiErrorException(
                        422,
                        "DUPLICATE_PRIMARY_REGION",
                        "Replica regions must not duplicate primaryRegion");
            }
            if (seen.add(norm)) {
                cleaned.add(norm);
            }
        }
        return List.copyOf(cleaned);
    }

    private static String validateConflictMode(String mode) {
        if (mode == null || !VALID_CONFLICT_MODES.contains(mode.trim().toUpperCase())) {
            throw new ApiErrorException(
                    422,
                    "INVALID_CONFLICT_RESOLUTION",
                    "conflictResolution must be LWW, CRDT_MERGE, or PRIMARY_WINS");
        }
        return mode.trim().toUpperCase();
    }

    private static int validateRpo(Integer rpo) {
        if (rpo == null || rpo < 1 || rpo > 3600) {
            throw new ApiErrorException(
                    422, "INVALID_RPO_SECONDS", "rpoSeconds must be between 1 and 3600");
        }
        return rpo;
    }

    private static String validateStatus(String status) {
        String norm = status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(norm)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be ACTIVE, PAUSED, or DEGRADED");
        }
        return norm;
    }

    private String canonicalizePayload(
            String topologyName,
            String primaryRegion,
            List<String> replicas,
            List<DagEdge> edges,
            String conflictMode,
            int rpoSeconds,
            String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("topologyName", topologyName);
        m.put("primaryRegion", primaryRegion);
        m.put("replicaRegions", replicas);
        m.put("dagEdges", edges);
        m.put("conflictResolution", conflictMode);
        m.put("rpoSeconds", rpoSeconds);
        m.put("status", status);
        return objectMapper.writeValueAsString(m);
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String id, String action, GeoReplicationRecord record) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("id", record.id());
        data.put("primaryRegion", record.primaryRegion());
        data.put("rpoSeconds", record.rpoSeconds());
        data.put("version", record.version());
        return new CloudEventEnvelope(
                R36GeoRepModels.CLOUDEVENT_SPECVERSION,
                UUID.randomUUID().toString(),
                R36GeoRepModels.CLOUDEVENT_SOURCE,
                R36GeoRepModels.CLOUDEVENT_TYPE,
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
