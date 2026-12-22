package stirling.software.SPDF.r15cisuite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiQualitySnapshotRecord;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CiStageNode;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.ConflictException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CreateSnapshotOutcome;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.CreateSnapshotRequest;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.GateEvaluationResult;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.NotFoundException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.RateLimitException;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UpdateSnapshotRequest;
import stirling.software.SPDF.r15cisuite.R15CiSuiteModels.UsageLedgerRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core domain service for Feature R43-F15 (Automated Contract, Load & Regression CI Suite).
 *
 * <p>Implements Kahn's topological DAG validation, hermetic contract/load/regression budget
 * evaluation with deterministic SHA-256 fixture checksums, per-tenant sliding-window circuit
 * breaking, per-tenant token-bucket rate limiting, SSE event streaming, and an immutable usage
 * ledger.
 */
@Service
public class R15CiSuiteService {

    public static final int CIRCUIT_BREAKER_THRESHOLD = 5;
    public static final Duration CIRCUIT_BREAKER_WINDOW = Duration.ofSeconds(30);
    public static final int DEFAULT_RATE_LIMIT_CAPACITY = 60;
    public static final double DEFAULT_REFILL_TOKENS_PER_SECOND = 1.0;
    private static final long SSE_TIMEOUT_MS = 30L * 60L * 1000L;

    private final R15CiSuiteRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int rateLimitCapacity;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Instant>> failureWindows =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    private static final class TokenBucket {
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(int initialTokens, long nowNanos) {
            this.tokens = initialTokens;
            this.lastRefillNanos = nowNanos;
        }
    }

    @Autowired
    public R15CiSuiteService(R15CiSuiteRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_CAPACITY,
                DEFAULT_REFILL_TOKENS_PER_SECOND);
    }

    public R15CiSuiteService(
            R15CiSuiteRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int rateLimitCapacity,
            double refillTokensPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (rateLimitCapacity <= 0) {
            throw new IllegalArgumentException("rateLimitCapacity must be positive");
        }
        if (refillTokensPerSecond <= 0.0) {
            throw new IllegalArgumentException("refillTokensPerSecond must be positive");
        }
        this.rateLimitCapacity = rateLimitCapacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
    }

    public CreateSnapshotOutcome createSnapshot(
            PlatformAuthPrincipal principal, String idempotencyKey, CreateSnapshotRequest request) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        String normalizedIdemKey = idempotencyKey.trim();
        validateCreateRequest(request);

        List<String> topoOrder = validateAndSortStageDag(request.stages());
        String requestHash = computeCanonicalRequestHash(request, topoOrder);

        Optional<CiQualitySnapshotRecord> existingOpt =
                repository.findByTenantAndIdempotencyKey(tenantId, normalizedIdemKey);
        if (existingOpt.isPresent()) {
            CiQualitySnapshotRecord existing = existingOpt.get();
            if (existing.requestHash().equals(requestHash)) {
                recordUsage(
                        principal,
                        "CREATE_SNAPSHOT_REPLAY",
                        existing.id(),
                        existing.gateStatus(),
                        elapsedMs(startNanos),
                        200);
                return new CreateSnapshotOutcome(existing, true);
            }
            recordUsage(
                    principal,
                    "CREATE_SNAPSHOT_CONFLICT",
                    existing.id(),
                    existing.gateStatus(),
                    elapsedMs(startNanos),
                    409);
            throw new ConflictException(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key already used with a divergent request payload");
        }

        GateEvaluationResult evaluation =
                evaluateGate(
                        tenantId,
                        request.suiteName().trim(),
                        request.commitSha().trim(),
                        request.p95LatencyMs(),
                        request.p99LatencyMs(),
                        request.p95BudgetMs(),
                        request.p99BudgetMs(),
                        request.passedTests(),
                        request.failedTests(),
                        request.skippedTests(),
                        request.stages(),
                        topoOrder);

        Instant now = clock.instant();
        CiQualitySnapshotRecord toSave =
                new CiQualitySnapshotRecord(
                        "cisnap_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        normalizedIdemKey,
                        requestHash,
                        request.suiteName().trim(),
                        request.commitSha().trim(),
                        request.p95LatencyMs(),
                        request.p99LatencyMs(),
                        request.p95BudgetMs(),
                        request.p99BudgetMs(),
                        request.passedTests(),
                        request.failedTests(),
                        request.skippedTests(),
                        evaluation.fixtureSha256(),
                        evaluation.topologicalStageOrder(),
                        request.stages(),
                        evaluation.gateStatus(),
                        evaluation.violations(),
                        evaluation.circuitBreakerOpen(),
                        1L,
                        principal.principalId(),
                        now,
                        now);

        CiQualitySnapshotRecord persisted = repository.insertSnapshot(toSave);
        boolean replayed = !persisted.id().equals(toSave.id());
        int status = replayed ? 200 : 201;

        recordUsage(
                principal,
                replayed ? "CREATE_SNAPSHOT_REPLAY" : "CREATE_SNAPSHOT",
                persisted.id(),
                persisted.gateStatus(),
                elapsedMs(startNanos),
                status);

        if (!replayed) {
            broadcastSnapshotEvent(tenantId, "snapshot.created", persisted);
            if (evaluation.circuitBreakerOpen()) {
                broadcastCircuitBreakerAlert(
                        tenantId, persisted.id(), evaluation.consecutiveFailuresInWindow());
            }
        }
        return new CreateSnapshotOutcome(persisted, replayed);
    }

    public List<CiQualitySnapshotRecord> listSnapshots(PlatformAuthPrincipal principal) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());
        List<CiQualitySnapshotRecord> snapshots = repository.listByTenant(principal.tenantId());
        recordUsage(principal, "LIST_SNAPSHOTS", null, null, elapsedMs(startNanos), 200);
        return snapshots;
    }

    public CiQualitySnapshotRecord getSnapshot(PlatformAuthPrincipal principal, String id) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Snapshot id must not be blank");
        }
        Optional<CiQualitySnapshotRecord> found =
                repository.findById(principal.tenantId(), id.trim());
        if (found.isEmpty()) {
            recordUsage(
                    principal,
                    "GET_SNAPSHOT_NOT_FOUND",
                    id.trim(),
                    null,
                    elapsedMs(startNanos),
                    404);
            throw new NotFoundException("CI snapshot not found: " + id.trim());
        }
        CiQualitySnapshotRecord snapshot = found.get();
        recordUsage(
                principal,
                "GET_SNAPSHOT",
                snapshot.id(),
                snapshot.gateStatus(),
                elapsedMs(startNanos),
                200);
        return snapshot;
    }

    public CiQualitySnapshotRecord updateSnapshot(
            PlatformAuthPrincipal principal, String id, UpdateSnapshotRequest request) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Snapshot id must not be blank");
        }
        if (request == null
                || request.expectedVersion() == null
                || request.expectedVersion() < 1L) {
            throw new IllegalArgumentException("expectedVersion (>= 1) is required for PATCH");
        }

        Optional<CiQualitySnapshotRecord> existingOpt = repository.findById(tenantId, id.trim());
        if (existingOpt.isEmpty()) {
            recordUsage(
                    principal,
                    "UPDATE_SNAPSHOT_NOT_FOUND",
                    id.trim(),
                    null,
                    elapsedMs(startNanos),
                    404);
            throw new NotFoundException("CI snapshot not found: " + id.trim());
        }
        CiQualitySnapshotRecord existing = existingOpt.get();

        String commitSha =
                request.commitSha() != null ? request.commitSha().trim() : existing.commitSha();
        long p95LatencyMs =
                request.p95LatencyMs() != null ? request.p95LatencyMs() : existing.p95LatencyMs();
        long p99LatencyMs =
                request.p99LatencyMs() != null ? request.p99LatencyMs() : existing.p99LatencyMs();
        long p95BudgetMs =
                request.p95BudgetMs() != null ? request.p95BudgetMs() : existing.p95BudgetMs();
        long p99BudgetMs =
                request.p99BudgetMs() != null ? request.p99BudgetMs() : existing.p99BudgetMs();
        int passedTests =
                request.passedTests() != null ? request.passedTests() : existing.passedTests();
        int failedTests =
                request.failedTests() != null ? request.failedTests() : existing.failedTests();
        int skippedTests =
                request.skippedTests() != null ? request.skippedTests() : existing.skippedTests();
        List<CiStageNode> stages = request.stages() != null ? request.stages() : existing.stages();

        validateMetrics(
                existing.suiteName(),
                commitSha,
                p95LatencyMs,
                p99LatencyMs,
                p95BudgetMs,
                p99BudgetMs,
                passedTests,
                failedTests,
                skippedTests);

        List<String> topoOrder = validateAndSortStageDag(stages);
        GateEvaluationResult evaluation =
                evaluateGate(
                        tenantId,
                        existing.suiteName(),
                        commitSha,
                        p95LatencyMs,
                        p99LatencyMs,
                        p95BudgetMs,
                        p99BudgetMs,
                        passedTests,
                        failedTests,
                        skippedTests,
                        stages,
                        topoOrder);

        CiQualitySnapshotRecord candidate =
                new CiQualitySnapshotRecord(
                        existing.id(),
                        tenantId,
                        existing.idempotencyKey(),
                        existing.requestHash(),
                        existing.suiteName(),
                        commitSha,
                        p95LatencyMs,
                        p99LatencyMs,
                        p95BudgetMs,
                        p99BudgetMs,
                        passedTests,
                        failedTests,
                        skippedTests,
                        evaluation.fixtureSha256(),
                        evaluation.topologicalStageOrder(),
                        stages,
                        evaluation.gateStatus(),
                        evaluation.violations(),
                        evaluation.circuitBreakerOpen(),
                        existing.version(),
                        existing.createdBy(),
                        existing.createdAt(),
                        clock.instant());

        try {
            CiQualitySnapshotRecord updated =
                    repository.updateSnapshotOptimistic(candidate, request.expectedVersion());
            recordUsage(
                    principal,
                    "UPDATE_SNAPSHOT",
                    updated.id(),
                    updated.gateStatus(),
                    elapsedMs(startNanos),
                    200);
            broadcastSnapshotEvent(tenantId, "snapshot.updated", updated);
            if (evaluation.circuitBreakerOpen()) {
                broadcastCircuitBreakerAlert(
                        tenantId, updated.id(), evaluation.consecutiveFailuresInWindow());
            }
            return updated;
        } catch (ConflictException ex) {
            recordUsage(
                    principal,
                    "UPDATE_SNAPSHOT_CONFLICT",
                    existing.id(),
                    existing.gateStatus(),
                    elapsedMs(startNanos),
                    409);
            throw ex;
        }
    }

    public void deleteSnapshot(PlatformAuthPrincipal principal, String id) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Snapshot id must not be blank");
        }
        String trimmedId = id.trim();
        boolean deleted = repository.deleteSnapshot(tenantId, trimmedId);
        if (!deleted) {
            recordUsage(
                    principal,
                    "DELETE_SNAPSHOT_NOT_FOUND",
                    trimmedId,
                    null,
                    elapsedMs(startNanos),
                    404);
            throw new NotFoundException("CI snapshot not found: " + trimmedId);
        }
        recordUsage(principal, "DELETE_SNAPSHOT", trimmedId, null, elapsedMs(startNanos), 200);
        broadcastDeletionEvent(tenantId, trimmedId);
    }

    public List<UsageLedgerRecord> listUsage(PlatformAuthPrincipal principal) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());
        List<UsageLedgerRecord> records = repository.listUsageByTenant(principal.tenantId());
        recordUsage(principal, "LIST_USAGE", null, null, elapsedMs(startNanos), 200);
        return records;
    }

    public SseEmitter subscribeStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(err -> cleanup.run());

        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("event", "stream.connected");
        hello.put("tenantId", tenantId);
        hello.put("timestamp", clock.instant().toString());
        try {
            emitter.send(SseEmitter.event().name("stream.connected").data(serializeJson(hello)));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    /**
     * Validates stage definitions and computes a deterministic topological ordering using Kahn's
     * algorithm with lexicographic tie-breaking. Rejects empty graphs, duplicate stage names,
     * unknown dependencies, self-dependencies, and cycles with {@link IllegalArgumentException}.
     */
    public static List<String> validateAndSortStageDag(List<CiStageNode> stages) {
        if (stages == null || stages.isEmpty()) {
            throw new IllegalArgumentException("At least one CI stage node is required");
        }
        Map<String, CiStageNode> byName = new LinkedHashMap<>();
        for (CiStageNode node : stages) {
            if (node == null || node.name().isBlank()) {
                throw new IllegalArgumentException("CI stage name must not be blank");
            }
            if (byName.putIfAbsent(node.name(), node) != null) {
                throw new IllegalArgumentException("Duplicate CI stage name: " + node.name());
            }
        }

        Map<String, List<String>> adjacency = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (String name : byName.keySet()) {
            adjacency.put(name, new ArrayList<>());
            inDegree.put(name, 0);
        }

        for (CiStageNode node : byName.values()) {
            Set<String> seenDeps = new HashSet<>();
            for (String dep : node.dependsOn()) {
                if (dep.isBlank()) {
                    throw new IllegalArgumentException("Blank dependency in stage: " + node.name());
                }
                if (dep.equals(node.name())) {
                    throw new IllegalArgumentException(
                            "Cyclic self-dependency detected on stage: " + node.name());
                }
                if (!byName.containsKey(dep)) {
                    throw new IllegalArgumentException(
                            "Stage '" + node.name() + "' depends on unknown stage '" + dep + "'");
                }
                if (seenDeps.add(dep)) {
                    adjacency.get(dep).add(node.name());
                    inDegree.put(node.name(), inDegree.get(node.name()) + 1);
                }
            }
        }

        PriorityQueue<String> ready = new PriorityQueue<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.add(entry.getKey());
            }
        }

        List<String> topoOrder = new ArrayList<>(byName.size());
        while (!ready.isEmpty()) {
            String current = ready.poll();
            topoOrder.add(current);
            for (String next : adjacency.get(current)) {
                int updatedDegree = inDegree.get(next) - 1;
                inDegree.put(next, updatedDegree);
                if (updatedDegree == 0) {
                    ready.add(next);
                }
            }
        }

        if (topoOrder.size() != byName.size()) {
            throw new IllegalArgumentException(
                    "Cyclic stage dependency detected in CI execution DAG");
        }
        return List.copyOf(topoOrder);
    }

    public static List<String> computeBudgetViolations(
            long p95LatencyMs,
            long p99LatencyMs,
            long p95BudgetMs,
            long p99BudgetMs,
            int failedTests,
            int skippedTests) {
        List<String> violations = new ArrayList<>();
        if (failedTests > 0) {
            violations.add("FAILED_TESTS_NON_ZERO: failedTests=" + failedTests);
        }
        if (skippedTests > 0) {
            violations.add("SKIPPED_TESTS_NON_ZERO: skippedTests=" + skippedTests);
        }
        if (p95LatencyMs > p95BudgetMs) {
            violations.add(
                    "P95_BUDGET_EXCEEDED: actual="
                            + p95LatencyMs
                            + "ms > budget="
                            + p95BudgetMs
                            + "ms");
        }
        if (p99LatencyMs > p99BudgetMs) {
            violations.add(
                    "P99_BUDGET_EXCEEDED: actual="
                            + p99LatencyMs
                            + "ms > budget="
                            + p99BudgetMs
                            + "ms");
        }
        return List.copyOf(violations);
    }

    public static String computeDeterministicFixtureSha256(
            String suiteName,
            String commitSha,
            long p95LatencyMs,
            long p99LatencyMs,
            long p95BudgetMs,
            long p99BudgetMs,
            int passedTests,
            int failedTests,
            int skippedTests,
            List<CiStageNode> stages,
            List<String> topoOrder) {
        List<CiStageNode> sortedStages =
                stages.stream().sorted(Comparator.comparing(CiStageNode::name)).toList();
        StringBuilder canonical = new StringBuilder(256);
        canonical.append("suite=").append(suiteName).append('\n');
        canonical.append("commit=").append(commitSha).append('\n');
        canonical.append("p95=").append(p95LatencyMs).append('/').append(p95BudgetMs).append('\n');
        canonical.append("p99=").append(p99LatencyMs).append('/').append(p99BudgetMs).append('\n');
        canonical
                .append("tests=")
                .append(passedTests)
                .append(':')
                .append(failedTests)
                .append(':')
                .append(skippedTests)
                .append('\n');
        canonical.append("order=").append(String.join(",", topoOrder)).append('\n');
        for (CiStageNode stage : sortedStages) {
            List<String> deps = new ArrayList<>(stage.dependsOn());
            Collections.sort(deps);
            canonical
                    .append("stage=")
                    .append(stage.name())
                    .append("<-")
                    .append(String.join(",", deps))
                    .append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    public boolean isCircuitBreakerOpen(String tenantId) {
        Deque<Instant> window = failureWindows.get(tenantId);
        if (window == null) {
            return false;
        }
        synchronized (window) {
            pruneFailureWindow(window, clock.instant());
            return window.size() >= CIRCUIT_BREAKER_THRESHOLD;
        }
    }

    private GateEvaluationResult evaluateGate(
            String tenantId,
            String suiteName,
            String commitSha,
            long p95LatencyMs,
            long p99LatencyMs,
            long p95BudgetMs,
            long p99BudgetMs,
            int passedTests,
            int failedTests,
            int skippedTests,
            List<CiStageNode> stages,
            List<String> topoOrder) {
        List<String> violations =
                computeBudgetViolations(
                        p95LatencyMs,
                        p99LatencyMs,
                        p95BudgetMs,
                        p99BudgetMs,
                        failedTests,
                        skippedTests);
        boolean passed = violations.isEmpty();
        String gateStatus =
                passed
                        ? R15CiSuiteModels.GATE_STATUS_PASSED
                        : R15CiSuiteModels.GATE_STATUS_FAILED_REGRESSION;
        String fixtureSha256 =
                computeDeterministicFixtureSha256(
                        suiteName,
                        commitSha,
                        p95LatencyMs,
                        p99LatencyMs,
                        p95BudgetMs,
                        p99BudgetMs,
                        passedTests,
                        failedTests,
                        skippedTests,
                        stages,
                        topoOrder);

        Deque<Instant> window = failureWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        int consecutiveFailures;
        boolean circuitOpen;
        synchronized (window) {
            Instant now = clock.instant();
            pruneFailureWindow(window, now);
            if (passed) {
                window.clear();
                consecutiveFailures = 0;
                circuitOpen = false;
            } else {
                window.addLast(now);
                consecutiveFailures = window.size();
                circuitOpen = consecutiveFailures >= CIRCUIT_BREAKER_THRESHOLD;
            }
        }
        return new GateEvaluationResult(
                gateStatus,
                passed,
                violations,
                topoOrder,
                fixtureSha256,
                circuitOpen,
                consecutiveFailures);
    }

    private void pruneFailureWindow(Deque<Instant> window, Instant now) {
        Instant cutoff = now.minus(CIRCUIT_BREAKER_WINDOW);
        while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
            window.removeFirst();
        }
    }

    private void enforceRateLimit(String tenantId) {
        long nowNanos = System.nanoTime();
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId, k -> new TokenBucket(rateLimitCapacity, nowNanos));
        synchronized (bucket) {
            long elapsedNanos = Math.max(0L, nowNanos - bucket.lastRefillNanos);
            double added = (elapsedNanos / 1_000_000_000.0) * refillTokensPerSecond;
            if (added > 0.0) {
                bucket.tokens = Math.min(rateLimitCapacity, bucket.tokens + added);
                bucket.lastRefillNanos = nowNanos;
            }
            if (bucket.tokens < 1.0) {
                long retryAfter = (long) Math.ceil((1.0 - bucket.tokens) / refillTokensPerSecond);
                throw new RateLimitException(
                        "Per-tenant CI suite rate limit exceeded for tenant " + tenantId,
                        Math.max(1L, retryAfter));
            }
            bucket.tokens -= 1.0;
        }
    }

    private void validateCreateRequest(CreateSnapshotRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        validateMetrics(
                request.suiteName(),
                request.commitSha(),
                request.p95LatencyMs(),
                request.p99LatencyMs(),
                request.p95BudgetMs(),
                request.p99BudgetMs(),
                request.passedTests(),
                request.failedTests(),
                request.skippedTests());
    }

    private void validateMetrics(
            String suiteName,
            String commitSha,
            long p95LatencyMs,
            long p99LatencyMs,
            long p95BudgetMs,
            long p99BudgetMs,
            int passedTests,
            int failedTests,
            int skippedTests) {
        if (suiteName == null || suiteName.isBlank()) {
            throw new IllegalArgumentException("suiteName must not be blank");
        }
        if (commitSha == null || commitSha.isBlank()) {
            throw new IllegalArgumentException("commitSha must not be blank");
        }
        if (p95LatencyMs < 0 || p99LatencyMs < 0) {
            throw new IllegalArgumentException("Latency measurements must be non-negative");
        }
        if (p95BudgetMs <= 0 || p99BudgetMs <= 0) {
            throw new IllegalArgumentException("Latency budgets must be strictly positive");
        }
        if (passedTests < 0 || failedTests < 0 || skippedTests < 0) {
            throw new IllegalArgumentException("Test counts must be non-negative");
        }
    }

    private String computeCanonicalRequestHash(
            CreateSnapshotRequest request, List<String> topoOrder) {
        return computeDeterministicFixtureSha256(
                request.suiteName().trim(),
                request.commitSha().trim(),
                request.p95LatencyMs(),
                request.p99LatencyMs(),
                request.p95BudgetMs(),
                request.p99BudgetMs(),
                request.passedTests(),
                request.failedTests(),
                request.skippedTests(),
                request.stages(),
                topoOrder);
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String operation,
            String snapshotId,
            String gateStatus,
            long latencyMs,
            int httpStatus) {
        String correlationId =
                (principal.correlationId() == null || principal.correlationId().isBlank())
                        ? UUID.randomUUID().toString()
                        : principal.correlationId();
        UsageLedgerRecord usage =
                new UsageLedgerRecord(
                        "ciuse_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        principal.principalId(),
                        operation,
                        snapshotId,
                        gateStatus,
                        latencyMs,
                        httpStatus,
                        correlationId,
                        clock.instant());
        repository.appendUsage(usage);
    }

    private void broadcastSnapshotEvent(
            String tenantId, String eventName, CiQualitySnapshotRecord snapshot) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", eventName);
        payload.put("snapshotId", snapshot.id());
        payload.put("tenantId", tenantId);
        payload.put("suiteName", snapshot.suiteName());
        payload.put("commitSha", snapshot.commitSha());
        payload.put("gateStatus", snapshot.gateStatus());
        payload.put("fixtureSha256", snapshot.fixtureSha256());
        payload.put("version", snapshot.version());
        payload.put("circuitBreakerOpen", snapshot.circuitBreakerOpen());
        payload.put("timestamp", clock.instant().toString());
        sendToSubscribers(list, eventName, serializeJson(payload));
    }

    private void broadcastCircuitBreakerAlert(
            String tenantId, String snapshotId, int consecutiveFailures) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "circuit_breaker.open");
        payload.put("tenantId", tenantId);
        payload.put("snapshotId", snapshotId);
        payload.put("consecutiveFailuresInWindow", consecutiveFailures);
        payload.put("windowSeconds", CIRCUIT_BREAKER_WINDOW.toSeconds());
        payload.put("timestamp", clock.instant().toString());
        sendToSubscribers(list, "circuit_breaker.open", serializeJson(payload));
    }

    private void broadcastDeletionEvent(String tenantId, String snapshotId) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "snapshot.deleted");
        payload.put("tenantId", tenantId);
        payload.put("snapshotId", snapshotId);
        payload.put("timestamp", clock.instant().toString());
        sendToSubscribers(list, "snapshot.deleted", serializeJson(payload));
    }

    private void sendToSubscribers(
            CopyOnWriteArrayList<SseEmitter> list, String eventName, String jsonPayload) {
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(jsonPayload));
            } catch (IOException | IllegalStateException ex) {
                list.remove(emitter);
            }
        }
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize SSE payload", ex);
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
