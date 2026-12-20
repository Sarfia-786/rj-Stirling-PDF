package stirling.software.SPDF.r28lightrag;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r28lightrag.R28LightRagModels.CloudEventEnvelope;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.CreateLightRagOutcome;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.CreateLightRagRequest;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.GraphEdge;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.LightRagContextRecord;
import stirling.software.SPDF.r28lightrag.R28LightRagModels.UsageLedgerRecord;

@Service
public class R28LightRagService {

    public static final String EVENT_TYPE =
            "com.signet.r43.r42_lightrag_multi_hop_context_enrichment.v1";
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "ARCHIVED", "DEGRADED");

    private final R28LightRagRepository repository;
    private final int maxRequestsPerMinute;
    private final Map<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R28LightRagService(R28LightRagRepository repository) {
        this(repository, 60);
    }

    public R28LightRagService(R28LightRagRepository repository, int maxRequestsPerMinute) {
        this.repository = repository;
        this.maxRequestsPerMinute = maxRequestsPerMinute;
    }

    public void checkRateLimit(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new TokenBucket(maxRequestsPerMinute, maxRequestsPerMinute / 60.0));
        if (!bucket.tryConsume()) {
            throw new RateLimitExceededException("Rate limit exceeded for tenant " + tenantId);
        }
    }

    public CreateLightRagOutcome create(
            String tenantId, String actor, String idempotencyKey, CreateLightRagRequest req) {
        checkRateLimit(tenantId);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (req.graphName() == null || req.graphName().isBlank()) {
            throw new IllegalArgumentException("graphName is required");
        }
        if (req.entitySeed() == null || req.entitySeed().isBlank()) {
            throw new IllegalArgumentException("entitySeed is required");
        }
        if (req.contextQuery() == null || req.contextQuery().isBlank()) {
            throw new IllegalArgumentException("contextQuery is required");
        }
        int maxHops = req.maxHops() == null ? 2 : req.maxHops();
        if (maxHops < 1 || maxHops > 5) {
            throw new IllegalArgumentException("maxHops must be between 1 and 5");
        }
        List<GraphEdge> edges = req.edges() == null ? List.of() : req.edges();
        validateAcyclicDag(edges);

        List<String> reachable = traverseBoundedHops(req.entitySeed().trim(), edges, maxHops);
        String subgraphSha256 = sha256Hex(req.graphName() + "|" + String.join(",", reachable));
        String canonicalPayload =
                String.join(
                        "|",
                        req.graphName().trim(),
                        req.entitySeed().trim(),
                        String.valueOf(maxHops),
                        req.contextQuery().trim(),
                        edges.toString());
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<LightRagContextRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey.trim());
        if (existing.isPresent()) {
            if (!existing.get().payloadSha256().equals(payloadSha256)) {
                throw new IllegalStateException(R28LightRagRepository.IDEMPOTENCY_CONFLICT);
            }
            return new CreateLightRagOutcome(existing.get(), true);
        }

        Instant now = Instant.now();
        LightRagContextRecord record =
                new LightRagContextRecord(
                        "rag-" + UUID.randomUUID(),
                        tenantId,
                        idempotencyKey.trim(),
                        req.graphName().trim(),
                        req.entitySeed().trim(),
                        maxHops,
                        req.contextQuery().trim(),
                        edges,
                        subgraphSha256,
                        reachable,
                        "ACTIVE",
                        false,
                        payloadSha256,
                        1L,
                        actor,
                        now,
                        now);
        LightRagContextRecord saved = repository.save(record);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(),
                        tenantId,
                        saved.id(),
                        "LIGHTRAG_CREATED",
                        1,
                        actor,
                        now));
        broadcastEvent(tenantId, saved, "LIGHTRAG_CREATED");
        return new CreateLightRagOutcome(saved, false);
    }

    public List<LightRagContextRecord> list(String tenantId) {
        checkRateLimit(tenantId);
        return repository.listByTenant(tenantId);
    }

    public Optional<LightRagContextRecord> get(String tenantId, String id) {
        checkRateLimit(tenantId);
        return repository.findById(tenantId, id);
    }

    public LightRagContextRecord update(
            String tenantId,
            String actor,
            String id,
            long expectedVersion,
            Integer maxHops,
            String status) {
        checkRateLimit(tenantId);
        LightRagContextRecord existing =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(() -> new IllegalArgumentException("NOT_FOUND"));
        int nextHops = maxHops == null ? existing.maxHops() : maxHops;
        if (nextHops < 1 || nextHops > 5) {
            throw new IllegalArgumentException("maxHops must be between 1 and 5");
        }
        String nextStatus =
                (status == null || status.isBlank())
                        ? existing.status()
                        : status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(nextStatus)) {
            throw new IllegalArgumentException("Unsupported status: " + status);
        }
        List<String> reachable =
                traverseBoundedHops(existing.entitySeed(), existing.edges(), nextHops);
        String subgraphSha256 = sha256Hex(existing.graphName() + "|" + String.join(",", reachable));
        Instant now = Instant.now();
        LightRagContextRecord updated =
                repository.updateOptimistic(
                        tenantId,
                        id,
                        expectedVersion,
                        nextHops,
                        nextStatus,
                        reachable,
                        subgraphSha256,
                        now);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(),
                        tenantId,
                        updated.id(),
                        "LIGHTRAG_UPDATED",
                        1,
                        actor,
                        now));
        broadcastEvent(tenantId, updated, "LIGHTRAG_UPDATED");
        return updated;
    }

    public boolean delete(String tenantId, String actor, String id) {
        checkRateLimit(tenantId);
        boolean deleted = repository.delete(tenantId, id);
        if (deleted) {
            repository.appendUsage(
                    new UsageLedgerRecord(
                            "usg-" + UUID.randomUUID(),
                            tenantId,
                            id,
                            "LIGHTRAG_DELETED",
                            1,
                            actor,
                            Instant.now()));
        }
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        checkRateLimit(tenantId);
        return repository.listUsage(tenantId);
    }

    public SseEmitter openStream(String tenantId) {
        checkRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(60_000L);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(e -> list.remove(emitter));
        return emitter;
    }

    public static void validateAcyclicDag(List<GraphEdge> edges) {
        Map<String, List<String>> adj = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        Set<String> nodes = new HashSet<>();
        for (GraphEdge e : edges) {
            if (e.from() == null || e.from().isBlank() || e.to() == null || e.to().isBlank()) {
                throw new IllegalArgumentException("Graph edge endpoints must be non-blank");
            }
            if (e.from().equals(e.to())) {
                throw new IllegalArgumentException("DAG cycle detected: self-loop on " + e.from());
            }
            nodes.add(e.from());
            nodes.add(e.to());
            adj.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            inDegree.put(e.to(), inDegree.getOrDefault(e.to(), 0) + 1);
            inDegree.putIfAbsent(e.from(), 0);
        }
        Deque<String> queue = new ArrayDeque<>();
        for (String n : nodes) {
            if (inDegree.getOrDefault(n, 0) == 0) {
                queue.add(n);
            }
        }
        int visited = 0;
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            visited++;
            for (String next : adj.getOrDefault(cur, List.of())) {
                int d = inDegree.get(next) - 1;
                inDegree.put(next, d);
                if (d == 0) {
                    queue.add(next);
                }
            }
        }
        if (visited != nodes.size()) {
            throw new IllegalArgumentException("DAG cycle detected in LightRAG graph edges");
        }
    }

    public static List<String> traverseBoundedHops(
            String seed, List<GraphEdge> edges, int maxHops) {
        Map<String, List<String>> adj = new HashMap<>();
        for (GraphEdge e : edges) {
            adj.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
        }
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> nodeQueue = new ArrayDeque<>();
        Deque<Integer> depthQueue = new ArrayDeque<>();
        visited.add(seed);
        nodeQueue.add(seed);
        depthQueue.add(0);
        while (!nodeQueue.isEmpty()) {
            String cur = nodeQueue.poll();
            int depth = depthQueue.poll();
            if (depth >= maxHops) {
                continue;
            }
            for (String next : adj.getOrDefault(cur, List.of())) {
                if (visited.add(next)) {
                    nodeQueue.add(next);
                    depthQueue.add(depth + 1);
                }
            }
        }
        return new ArrayList<>(visited);
    }

    private void broadcastEvent(String tenantId, LightRagContextRecord record, String action) {
        List<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", record.id());
        data.put("graphName", record.graphName());
        data.put("action", action);
        data.put("version", record.version());
        CloudEventEnvelope env =
                new CloudEventEnvelope(
                        "1.0",
                        "ce-" + UUID.randomUUID(),
                        "/rj_stirling_pdf/lightrag",
                        EVENT_TYPE,
                        tenantId,
                        Instant.now().toString(),
                        data);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("lightrag").data(env));
            } catch (Exception e) {
                list.remove(emitter);
            }
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA256_FAILED", e);
        }
    }

    public static class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException(String message) {
            super(message);
        }
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSec;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(double capacity, double refillPerSec) {
            this.capacity = capacity;
            this.refillPerSec = refillPerSec;
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryConsume() {
            long now = System.nanoTime();
            double elapsedSec = (now - lastRefillNanos) / 1_000_000_000.0;
            tokens = Math.min(capacity, tokens + elapsedSec * refillPerSec);
            lastRefillNanos = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
