package stirling.software.SPDF.r31helm;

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
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r31helm.R31HelmModels.CloudEventEnvelope;
import stirling.software.SPDF.r31helm.R31HelmModels.CreateHelmBundleRequest;
import stirling.software.SPDF.r31helm.R31HelmModels.CreateHelmOutcome;
import stirling.software.SPDF.r31helm.R31HelmModels.HelmBundleRecord;
import stirling.software.SPDF.r31helm.R31HelmModels.UsageLedgerRecord;

@Service
public class R31HelmService {

    public static final String EVENT_TYPE =
            "com.signet.r43.air_gapped_sovereign_docker_helm_bundle.v1";
    private static final Pattern SEMVER = Pattern.compile("^\\d+\\.\\d+\\.\\d+(-[A-Za-z0-9.]+)?$");
    private static final Pattern PINNED_DIGEST = Pattern.compile("^sha256:[0-9a-f]{64}$");
    private static final Set<String> VALID_STATUSES =
            Set.of("VALIDATED", "PACKAGED", "DEPLOYED", "REVOKED");

    private final R31HelmRepository repository;
    private final int maxRequestsPerMinute;
    private final Map<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R31HelmService(R31HelmRepository repository) {
        this(repository, 60);
    }

    public R31HelmService(R31HelmRepository repository, int maxRequestsPerMinute) {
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

    public CreateHelmOutcome create(
            String tenantId, String actor, String idempotencyKey, CreateHelmBundleRequest req) {
        checkRateLimit(tenantId);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (req.releaseName() == null || req.releaseName().isBlank()) {
            throw new IllegalArgumentException("releaseName is required");
        }
        if (req.chartVersion() == null || !SEMVER.matcher(req.chartVersion().trim()).matches()) {
            throw new IllegalArgumentException("chartVersion must be valid semver");
        }
        if (req.imageDigest() == null
                || !PINNED_DIGEST.matcher(req.imageDigest().trim().toLowerCase()).matches()) {
            throw new IllegalArgumentException(
                    "imageDigest must be pinned as sha256:<64 hex chars>; floating tags are forbidden");
        }
        if (req.registryMirror() == null || req.registryMirror().isBlank()) {
            throw new IllegalArgumentException("registryMirror is required");
        }
        boolean airGapped = req.airGapped() == null || req.airGapped();
        String canonical =
                String.join(
                        "|",
                        req.releaseName().trim(),
                        req.chartVersion().trim(),
                        req.imageDigest().trim().toLowerCase(),
                        String.valueOf(airGapped),
                        req.registryMirror().trim());
        String payloadSha256 = sha256Hex(canonical);
        Optional<HelmBundleRecord> ex =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey.trim());
        if (ex.isPresent()) {
            if (!ex.get().payloadSha256().equals(payloadSha256)) {
                throw new IllegalStateException(R31HelmRepository.IDEMPOTENCY_CONFLICT);
            }
            return new CreateHelmOutcome(ex.get(), true);
        }
        Instant now = Instant.now();
        String id = "hlm-" + UUID.randomUUID();
        HelmBundleRecord r =
                new HelmBundleRecord(
                        id,
                        tenantId,
                        idempotencyKey.trim(),
                        req.releaseName().trim(),
                        req.chartVersion().trim(),
                        req.imageDigest().trim().toLowerCase(),
                        airGapped,
                        req.registryMirror().trim(),
                        sha256Hex(id + ":" + canonical),
                        "VALIDATED",
                        payloadSha256,
                        1L,
                        actor,
                        now,
                        now);
        HelmBundleRecord saved = repository.save(r);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(),
                        tenantId,
                        saved.id(),
                        "BUNDLE_CREATED",
                        1,
                        actor,
                        now));
        broadcast(tenantId, saved, "BUNDLE_CREATED");
        return new CreateHelmOutcome(saved, false);
    }

    public List<HelmBundleRecord> list(String tenantId) {
        checkRateLimit(tenantId);
        return repository.listByTenant(tenantId);
    }

    public Optional<HelmBundleRecord> get(String tenantId, String id) {
        checkRateLimit(tenantId);
        return repository.findById(tenantId, id);
    }

    public HelmBundleRecord updateStatus(
            String tenantId, String actor, String id, long expectedVersion, String status) {
        checkRateLimit(tenantId);
        if (status == null || !VALID_STATUSES.contains(status.trim().toUpperCase())) {
            throw new IllegalArgumentException("Unsupported status: " + status);
        }
        Instant now = Instant.now();
        HelmBundleRecord updated =
                repository.updateStatusOptimistic(
                        tenantId, id, expectedVersion, status.trim().toUpperCase(), now);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg-" + UUID.randomUUID(), tenantId, id, "BUNDLE_UPDATED", 1, actor, now));
        broadcast(tenantId, updated, "BUNDLE_UPDATED");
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
                            "BUNDLE_DELETED",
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

    private void broadcast(String tenantId, HelmBundleRecord r, String action) {
        List<SseEmitter> list = emittersByTenant.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", r.id());
        data.put("status", r.status());
        data.put("action", action);
        CloudEventEnvelope env =
                new CloudEventEnvelope(
                        "1.0",
                        "ce-" + UUID.randomUUID(),
                        "/rj_stirling_pdf/helm-bundle",
                        EVENT_TYPE,
                        tenantId,
                        Instant.now().toString(),
                        data);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("helm-bundle").data(env));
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
