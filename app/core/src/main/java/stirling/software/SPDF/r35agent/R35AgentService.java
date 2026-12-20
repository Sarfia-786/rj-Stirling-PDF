package stirling.software.SPDF.r35agent;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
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

import stirling.software.SPDF.r35agent.R35AgentModels.CloudEventEnvelope;
import stirling.software.SPDF.r35agent.R35AgentModels.CreateAgentOutcome;
import stirling.software.SPDF.r35agent.R35AgentModels.CreateAgentRequest;
import stirling.software.SPDF.r35agent.R35AgentModels.DomainAgentRecord;
import stirling.software.SPDF.r35agent.R35AgentModels.UsageLedgerRecord;

@Service
public class R35AgentService {

    public static final String EVENT_TYPE =
            "com.signet.r43.self_optimizing_autonomous_domain_agent_v2.v1";
    private static final Set<String> VALID_STATUSES =
            Set.of("ACTIVE", "OPTIMIZING", "PAUSED", "DEGRADED", "COMPLETED");

    private final R35AgentRepository repository;
    private final int maxRequestsPerMinute;
    private final Map<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R35AgentService(R35AgentRepository repository) {
        this(repository, 60);
    }

    public R35AgentService(R35AgentRepository repository, int maxRequestsPerMinute) {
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

    public CreateAgentOutcome create(
            String tenantId, String actor, String idempotencyKey, CreateAgentRequest req) {
        checkRateLimit(tenantId);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (req.agentName() == null || req.agentName().isBlank()) {
            throw new IllegalArgumentException("agentName is required");
        }
        if (req.goalPrompt() == null || req.goalPrompt().isBlank()) {
            throw new IllegalArgumentException("goalPrompt is required");
        }
        int maxIter = req.maxIterations() == null ? 5 : req.maxIterations();
        if (maxIter < 1 || maxIter > 20) {
            throw new IllegalArgumentException("maxIterations must be between 1 and 20");
        }
        if (req.baselineLatencyMs() == null
                || !Double.isFinite(req.baselineLatencyMs())
                || req.baselineLatencyMs() <= 0) {
            throw new IllegalArgumentException("baselineLatencyMs must be positive");
        }
        if (req.targetLatencyMs() == null
                || !Double.isFinite(req.targetLatencyMs())
                || req.targetLatencyMs() <= 0) {
            throw new IllegalArgumentException("targetLatencyMs must be positive");
        }
        String canonical =
                String.join(
                        "|",
                        req.agentName().trim(),
                        req.goalPrompt().trim(),
                        String.valueOf(maxIter),
                        String.valueOf(req.targetLatencyMs()),
                        String.valueOf(req.baselineLatencyMs()));
        String payloadSha256 = sha256Hex(canonical);
        Optional<DomainAgentRecord> ex =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey.trim());
        if (ex.isPresent()) {
            if (!ex.get().payloadSha256().equals(payloadSha256)) {
                throw new IllegalStateException(R35AgentRepository.IDEMPOTENCY_CONFLICT);
            }
            return new CreateAgentOutcome(ex.get(), true);
        }
        Instant now = Instant.now();
        String id = "agt-" + UUID.randomUUID();
        DomainAgentRecord r =
                new DomainAgentRecord(
                        id,
                        tenantId,
                        idempotencyKey.trim(),
                        req.agentName().trim(),
                        req.goalPrompt().trim(),
                        maxIter,
                        req.targetLatencyMs(),
                        req.baselineLatencyMs(),
                        req.baselineLatencyMs(),
                        0.0,
                        false,
                        "ACTIVE",
                        sha256Hex(id + ":" + canonical),
                        payloadSha256,
                        1L,
                        actor,
                        now,
                        now);
        DomainAgentRecord saved = repository.save(r);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(),
                        tenantId,
                        saved.id(),
                        "AGENT_CREATED",
                        1,
                        actor,
                        now));
        broadcast(tenantId, saved, "AGENT_CREATED");
        return new CreateAgentOutcome(saved, false);
    }

    public List<DomainAgentRecord> list(String tenantId) {
        checkRateLimit(tenantId);
        return repository.listByTenant(tenantId);
    }

    public Optional<DomainAgentRecord> get(String tenantId, String id) {
        checkRateLimit(tenantId);
        return repository.findById(tenantId, id);
    }

    public DomainAgentRecord update(
            String tenantId,
            String actor,
            String id,
            long expectedVersion,
            String status,
            Double observedLatencyMs) {
        checkRateLimit(tenantId);
        DomainAgentRecord ex =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(() -> new IllegalArgumentException("NOT_FOUND"));
        double nextObserved =
                observedLatencyMs == null ? ex.observedLatencyMs() : observedLatencyMs;
        if (!Double.isFinite(nextObserved) || nextObserved <= 0) {
            throw new IllegalArgumentException("observedLatencyMs must be positive");
        }
        double improvementPct =
                ((ex.baselineLatencyMs() - nextObserved) / ex.baselineLatencyMs()) * 100.0;
        boolean degraded = nextObserved > ex.baselineLatencyMs();
        String nextStatus =
                (status == null || status.isBlank())
                        ? (degraded ? "DEGRADED" : ex.status())
                        : status.trim().toUpperCase();
        if (!VALID_STATUSES.contains(nextStatus)) {
            throw new IllegalArgumentException("Unsupported status: " + status);
        }
        if (degraded && !"PAUSED".equals(nextStatus)) {
            nextStatus = "DEGRADED";
        }
        Instant now = Instant.now();
        DomainAgentRecord updated =
                repository.updateOptimistic(
                        tenantId,
                        id,
                        expectedVersion,
                        nextStatus,
                        nextObserved,
                        improvementPct,
                        degraded,
                        now);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(), tenantId, id, "AGENT_UPDATED", 1, actor, now));
        broadcast(tenantId, updated, "AGENT_UPDATED");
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
                            "AGENT_DELETED",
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

    private void broadcast(String tenantId, DomainAgentRecord r, String action) {
        List<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", r.id());
        data.put("status", r.status());
        data.put("improvementPct", r.improvementPct());
        data.put("action", action);
        CloudEventEnvelope env =
                new CloudEventEnvelope(
                        "1.0",
                        "ce-" + UUID.randomUUID(),
                        "/rj_stirling_pdf/domain-agent-v2",
                        EVENT_TYPE,
                        tenantId,
                        Instant.now().toString(),
                        data);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("domain-agent-v2").data(env));
            } catch (Exception e) {
                list.remove(emitter);
            }
        }
    }

    private static String sha256Hex(String input) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(input.getBytes(StandardCharsets.UTF_8)));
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
            tokens =
                    Math.min(
                            capacity,
                            tokens + ((now - lastRefillNanos) / 1_000_000_000.0) * refillPerSec);
            lastRefillNanos = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
