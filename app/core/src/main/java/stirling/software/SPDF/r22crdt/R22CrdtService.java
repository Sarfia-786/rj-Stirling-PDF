package stirling.software.SPDF.r22crdt;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r22crdt.R22CrdtModels.ApplyDeltaOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.ApplyDeltaRequest;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CrdtDeltaRecord;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CrdtSnapshotRecord;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CreateSnapshotOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.CreateSnapshotRequest;
import stirling.software.SPDF.r22crdt.R22CrdtModels.DeleteSnapshotOutcome;
import stirling.software.SPDF.r22crdt.R22CrdtModels.PresenceUpdate;
import stirling.software.SPDF.r22crdt.R22CrdtModels.UsageLedgerRecord;
import stirling.software.SPDF.r22crdt.R22CrdtRepository.InsertOrReplayResult;
import stirling.software.SPDF.r22crdt.R22CrdtRepository.SnapshotNotFoundException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core service for R43-F22 CRDT multiplayer co-editing and presence.
 *
 * <p>Provides deterministic commutative/associative/idempotent state-vector delta merging with
 * SHA-256 snapshot integrity digests, 25-editor presence capping, per-tenant sliding-window circuit
 * breaking (5 failures within 30s), per-tenant adaptive token-bucket rate limiting, CloudEvents 1.0
 * emission, SSE fan-out, and an immutable usage ledger.
 */
@Service
public class R22CrdtService {

    public static final int MAX_ACTIVE_EDITORS = 25;
    public static final int CIRCUIT_BREAKER_FAILURE_THRESHOLD = 5;
    public static final Duration CIRCUIT_BREAKER_WINDOW = Duration.ofSeconds(30);
    public static final String CLOUDEVENT_SPEC_VERSION = "1.0";
    public static final String CLOUDEVENT_TYPE =
            "com.signet.r43.r11_crdt_multiplayer_co_editing_presence.v1";
    public static final String CLOUDEVENT_SOURCE = "/api/v2/rj_stirling_pdf/collab-crdt";

    public static final class RateLimitExceededException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitExceededException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillTokensPerSecond;
        private double availableTokens;
        private Instant lastRefillAt;

        TokenBucket(double capacity, double refillTokensPerSecond, Instant now) {
            this.capacity = capacity;
            this.refillTokensPerSecond = refillTokensPerSecond;
            this.availableTokens = capacity;
            this.lastRefillAt = now;
        }

        synchronized boolean tryConsume(Instant now) {
            double elapsedSeconds =
                    Math.max(0.0, Duration.between(lastRefillAt, now).toMillis() / 1000.0);
            if (elapsedSeconds > 0.0) {
                availableTokens =
                        Math.min(
                                capacity,
                                availableTokens + (elapsedSeconds * refillTokensPerSecond));
                lastRefillAt = now;
            }
            if (availableTokens >= 1.0) {
                availableTokens -= 1.0;
                return true;
            }
            return false;
        }

        synchronized long retryAfterSeconds() {
            if (refillTokensPerSecond <= 0.0) {
                return 60L;
            }
            double needed = Math.max(0.0, 1.0 - availableTokens);
            return Math.max(1L, (long) Math.ceil(needed / refillTokensPerSecond));
        }
    }

    private static final class SlidingWindowCircuitBreaker {
        private final Deque<Instant> failures = new ArrayDeque<>();

        synchronized void recordFailure(Instant now) {
            prune(now);
            failures.addLast(now);
        }

        synchronized void recordSuccess(Instant now) {
            prune(now);
        }

        synchronized boolean isOpen(Instant now) {
            prune(now);
            return failures.size() >= CIRCUIT_BREAKER_FAILURE_THRESHOLD;
        }

        synchronized int recentFailureCount(Instant now) {
            prune(now);
            return failures.size();
        }

        private void prune(Instant now) {
            Instant cutoff = now.minus(CIRCUIT_BREAKER_WINDOW);
            while (!failures.isEmpty() && failures.peekFirst().isBefore(cutoff)) {
                failures.pollFirst();
            }
        }
    }

    private final R22CrdtRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final double rateLimitCapacity;
    private final double rateLimitRefillPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SlidingWindowCircuitBreaker> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseEmitters =
            new ConcurrentHashMap<>();

    @Autowired
    public R22CrdtService(R22CrdtRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, Clock.systemUTC(), 60.0, 1.0);
    }

    public R22CrdtService(
            R22CrdtRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            double rateLimitCapacity,
            double rateLimitRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1.0, rateLimitCapacity);
        this.rateLimitRefillPerSecond = Math.max(0.0, rateLimitRefillPerSecond);
    }

    /**
     * Pure deterministic CRDT state-vector merge: for every clientId, mergedClock[clientId] =
     * max(existing, incoming). Commutative, associative, and idempotent.
     */
    public static Map<String, Long> mergeStateVectors(
            Map<String, Long> existing, Map<String, Long> incoming) {
        TreeMap<String, Long> merged = new TreeMap<>();
        if (existing != null) {
            for (Map.Entry<String, Long> e : existing.entrySet()) {
                validateVectorEntry(e.getKey(), e.getValue());
                merged.put(e.getKey().trim(), e.getValue());
            }
        }
        if (incoming != null) {
            for (Map.Entry<String, Long> e : incoming.entrySet()) {
                validateVectorEntry(e.getKey(), e.getValue());
                String key = e.getKey().trim();
                long incomingVal = e.getValue();
                merged.merge(key, incomingVal, Math::max);
            }
        }
        return Collections.unmodifiableMap(merged);
    }

    public static long computeLamportClock(long previousClock, Map<String, Long> stateVector) {
        long maxClock = Math.max(0L, previousClock);
        if (stateVector != null) {
            for (Long v : stateVector.values()) {
                if (v != null && v > maxClock) {
                    maxClock = v;
                }
            }
        }
        return maxClock;
    }

    public String computeSnapshotSha256(
            String documentId, String roomName, Map<String, Long> stateVector) {
        TreeMap<String, Long> canonicalVector = new TreeMap<>();
        if (stateVector != null) {
            canonicalVector.putAll(stateVector);
        }
        String canonical =
                documentId + "|" + roomName + "|" + serializeCanonicalJson(canonicalVector);
        return sha256Hex(canonical);
    }

    public CreateSnapshotOutcome createSnapshot(
            String tenantId,
            String principalId,
            CreateSnapshotRequest request,
            String headerIdempotencyKey) {
        enforceRateLimit(tenantId);
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        String documentId = requireNonBlank(request.documentId(), "documentId");
        String roomName = requireNonBlank(request.roomName(), "roomName");
        String idempotencyKey =
                (headerIdempotencyKey != null && !headerIdempotencyKey.isBlank())
                        ? headerIdempotencyKey.trim()
                        : (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()
                                ? request.idempotencyKey().trim()
                                : UUID.randomUUID().toString());

        Map<String, Long> initialVector = mergeStateVectors(Map.of(), request.initialStateVector());
        List<PresenceUpdate> activeEditors = mergePresence(List.of(), request.activeEditors());
        long lamportClock = computeLamportClock(0L, initialVector);
        String snapshotSha256 = computeSnapshotSha256(documentId, roomName, initialVector);
        String payloadSha256 =
                computeCreatePayloadSha256(documentId, roomName, initialVector, activeEditors);

        Instant now = clock.instant();
        boolean degradedMode = isCircuitOpen(tenantId);
        String snapshotId =
                "crdt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        CrdtSnapshotRecord candidate =
                new CrdtSnapshotRecord(
                        snapshotId,
                        tenantId,
                        idempotencyKey,
                        documentId,
                        roomName,
                        initialVector,
                        snapshotSha256,
                        lamportClock,
                        activeEditors,
                        degradedMode ? "DEGRADED" : "ACTIVE",
                        degradedMode,
                        payloadSha256,
                        1L,
                        principalId,
                        now,
                        now);

        InsertOrReplayResult result;
        try {
            result = repository.insertSnapshotIdempotent(candidate);
            recordCircuitSuccess(tenantId);
        } catch (R22CrdtRepository.IdempotencyConflictException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        CrdtSnapshotRecord persisted = result.record();
        Map<String, Object> cloudEvent =
                buildCloudEvent(
                        tenantId,
                        persisted.id(),
                        result.replayed() ? "snapshot.replayed" : "snapshot.created",
                        Map.of(
                                "snapshotId", persisted.id(),
                                "documentId", persisted.documentId(),
                                "roomName", persisted.roomName(),
                                "lamportClock", persisted.lamportClock(),
                                "snapshotSha256", persisted.snapshotSha256(),
                                "version", persisted.version(),
                                "activeEditors", persisted.activeEditors().size(),
                                "degradedMode", persisted.degradedMode()));

        if (!result.replayed()) {
            long payloadBytes =
                    serializeCanonicalJson(persisted).getBytes(StandardCharsets.UTF_8).length;
            repository.appendUsage(
                    new UsageLedgerRecord(
                            "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                            tenantId,
                            principalId,
                            persisted.id(),
                            "SNAPSHOT_CREATE",
                            persisted.stateVector().size(),
                            persisted.activeEditors().size(),
                            payloadBytes,
                            String.valueOf(cloudEvent.get("id")),
                            now));
            broadcastEvent(tenantId, cloudEvent);
        }

        return new CreateSnapshotOutcome(persisted, result.replayed(), cloudEvent);
    }

    public List<CrdtSnapshotRecord> listSnapshots(String tenantId) {
        enforceRateLimit(tenantId);
        return repository.listSnapshotsByTenant(tenantId);
    }

    public CrdtSnapshotRecord getSnapshot(String tenantId, String snapshotId) {
        enforceRateLimit(tenantId);
        requireNonBlank(snapshotId, "snapshotId");
        return repository
                .findSnapshot(tenantId, snapshotId)
                .orElseThrow(
                        () -> new SnapshotNotFoundException("Snapshot not found: " + snapshotId));
    }

    public ApplyDeltaOutcome applyDelta(
            String tenantId, String principalId, String snapshotId, ApplyDeltaRequest request) {
        enforceRateLimit(tenantId);
        requireNonBlank(snapshotId, "snapshotId");
        if (request == null) {
            throw new IllegalArgumentException("Delta request must not be null");
        }
        String clientId = requireNonBlank(request.clientId(), "clientId");
        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new IllegalArgumentException("expectedVersion must be a positive integer");
        }
        if (request.deltaStateVector().isEmpty() && request.presenceUpdates().isEmpty()) {
            throw new IllegalArgumentException(
                    "deltaStateVector or presenceUpdates must be non-empty");
        }

        CrdtSnapshotRecord existing =
                repository
                        .findSnapshot(tenantId, snapshotId)
                        .orElseThrow(
                                () ->
                                        new SnapshotNotFoundException(
                                                "Snapshot not found: " + snapshotId));

        Map<String, Long> mergedVector =
                mergeStateVectors(existing.stateVector(), request.deltaStateVector());
        List<PresenceUpdate> mergedEditors =
                mergePresence(existing.activeEditors(), request.presenceUpdates());
        long nextLamportClock = computeLamportClock(existing.lamportClock(), mergedVector);
        String nextSnapshotSha256 =
                computeSnapshotSha256(existing.documentId(), existing.roomName(), mergedVector);

        Instant now = clock.instant();
        boolean degradedMode = isCircuitOpen(tenantId);
        long nextVersion = existing.version() + 1L;

        CrdtSnapshotRecord updatedCandidate =
                new CrdtSnapshotRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.documentId(),
                        existing.roomName(),
                        mergedVector,
                        nextSnapshotSha256,
                        nextLamportClock,
                        mergedEditors,
                        degradedMode ? "DEGRADED" : "ACTIVE",
                        degradedMode,
                        existing.payloadSha256(),
                        nextVersion,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);

        CrdtDeltaRecord deltaRecord =
                new CrdtDeltaRecord(
                        "dlt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        existing.id(),
                        tenantId,
                        clientId,
                        request.deltaStateVector(),
                        nextLamportClock,
                        nextSnapshotSha256,
                        principalId,
                        now);

        CrdtSnapshotRecord persisted;
        try {
            persisted =
                    repository.updateSnapshotAndRecordDelta(
                            updatedCandidate, request.expectedVersion(), deltaRecord);
            recordCircuitSuccess(tenantId);
        } catch (R22CrdtRepository.VersionConflictException | SnapshotNotFoundException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            recordCircuitFailure(tenantId);
            throw ex;
        }

        Map<String, Object> cloudEvent =
                buildCloudEvent(
                        tenantId,
                        persisted.id(),
                        "delta.merged",
                        Map.of(
                                "snapshotId", persisted.id(),
                                "deltaId", deltaRecord.id(),
                                "clientId", clientId,
                                "lamportClock", persisted.lamportClock(),
                                "snapshotSha256", persisted.snapshotSha256(),
                                "version", persisted.version(),
                                "activeEditors", persisted.activeEditors().size(),
                                "degradedMode", persisted.degradedMode()));

        long payloadBytes =
                serializeCanonicalJson(deltaRecord).getBytes(StandardCharsets.UTF_8).length;
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        tenantId,
                        principalId,
                        persisted.id(),
                        "DELTA_MERGE",
                        request.deltaStateVector().size(),
                        persisted.activeEditors().size(),
                        payloadBytes,
                        String.valueOf(cloudEvent.get("id")),
                        now));

        broadcastEvent(tenantId, cloudEvent);
        return new ApplyDeltaOutcome(persisted, deltaRecord, cloudEvent);
    }

    public DeleteSnapshotOutcome deleteSnapshot(
            String tenantId, String principalId, String snapshotId) {
        enforceRateLimit(tenantId);
        requireNonBlank(snapshotId, "snapshotId");
        boolean deleted = repository.deleteSnapshot(tenantId, snapshotId);
        if (!deleted) {
            throw new SnapshotNotFoundException("Snapshot not found: " + snapshotId);
        }
        Instant now = clock.instant();
        Map<String, Object> cloudEvent =
                buildCloudEvent(
                        tenantId,
                        snapshotId,
                        "snapshot.deleted",
                        Map.of("snapshotId", snapshotId, "deletedBy", principalId));

        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        tenantId,
                        principalId,
                        snapshotId,
                        "SNAPSHOT_DELETE",
                        0,
                        0,
                        0L,
                        String.valueOf(cloudEvent.get("id")),
                        now));

        broadcastEvent(tenantId, cloudEvent);
        return new DeleteSnapshotOutcome(snapshotId, true, cloudEvent);
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        enforceRateLimit(tenantId);
        return repository.listUsageByTenant(tenantId);
    }

    public List<CrdtDeltaRecord> listDeltas(String tenantId, String snapshotId) {
        enforceRateLimit(tenantId);
        return repository.listDeltasBySnapshot(tenantId, snapshotId);
    }

    public SseEmitter subscribe(String tenantId, String principalId) {
        enforceRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmitters.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        Map<String, Object> connectedEvent =
                buildCloudEvent(
                        tenantId,
                        "stream",
                        "stream.connected",
                        Map.of(
                                "principalId",
                                principalId,
                                "degradedMode",
                                isCircuitOpen(tenantId)));
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(String.valueOf(connectedEvent.get("id")))
                            .name(CLOUDEVENT_TYPE)
                            .data(connectedEvent));
        } catch (IOException ex) {
            cleanup.run();
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public boolean isCircuitOpen(String tenantId) {
        SlidingWindowCircuitBreaker cb = circuitBreakers.get(tenantId);
        return cb != null && cb.isOpen(clock.instant());
    }

    public int recentCircuitFailureCount(String tenantId) {
        SlidingWindowCircuitBreaker cb = circuitBreakers.get(tenantId);
        return cb == null ? 0 : cb.recentFailureCount(clock.instant());
    }

    public void recordCircuitFailure(String tenantId) {
        circuitBreakers
                .computeIfAbsent(tenantId, k -> new SlidingWindowCircuitBreaker())
                .recordFailure(clock.instant());
    }

    public void recordCircuitSuccess(String tenantId) {
        SlidingWindowCircuitBreaker cb = circuitBreakers.get(tenantId);
        if (cb != null) {
            cb.recordSuccess(clock.instant());
        }
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        k -> new TokenBucket(rateLimitCapacity, rateLimitRefillPerSecond, now));
        if (!bucket.tryConsume(now)) {
            throw new RateLimitExceededException(
                    "Rate limit exceeded for tenant " + tenantId, bucket.retryAfterSeconds());
        }
    }

    private List<PresenceUpdate> mergePresence(
            List<PresenceUpdate> existing, List<PresenceUpdate> incoming) {
        Map<String, PresenceUpdate> byEditor = new LinkedHashMap<>();
        if (existing != null) {
            for (PresenceUpdate p : existing) {
                if (p != null && p.editorId() != null && !p.editorId().isBlank()) {
                    byEditor.put(p.editorId().trim(), p);
                }
            }
        }
        if (incoming != null) {
            for (PresenceUpdate p : incoming) {
                if (p == null) {
                    continue;
                }
                String editorId = requireNonBlank(p.editorId(), "presence.editorId");
                if (p.pageNumber() < 0) {
                    throw new IllegalArgumentException("presence.pageNumber must be >= 0");
                }
                if ("OFFLINE".equals(p.status()) || "LEFT".equals(p.status())) {
                    byEditor.remove(editorId);
                } else {
                    PresenceUpdate normalized =
                            new PresenceUpdate(
                                    editorId,
                                    (p.displayName() == null || p.displayName().isBlank())
                                            ? editorId
                                            : p.displayName().trim(),
                                    p.pageNumber(),
                                    p.cursorX(),
                                    p.cursorY(),
                                    p.colorHex(),
                                    p.status(),
                                    p.lastSeenAt() == null ? clock.instant() : p.lastSeenAt());
                    byEditor.put(editorId, normalized);
                }
            }
        }
        if (byEditor.size() > MAX_ACTIVE_EDITORS) {
            throw new IllegalArgumentException(
                    "Active editor presence limit exceeded: max "
                            + MAX_ACTIVE_EDITORS
                            + " concurrent editors per room");
        }
        List<PresenceUpdate> sorted = new ArrayList<>(byEditor.values());
        sorted.sort(Comparator.comparing(PresenceUpdate::editorId));
        return Collections.unmodifiableList(sorted);
    }

    private Map<String, Object> buildCloudEvent(
            String tenantId, String subject, String action, Map<String, Object> data) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", CLOUDEVENT_SPEC_VERSION);
        envelope.put("type", CLOUDEVENT_TYPE);
        envelope.put("source", CLOUDEVENT_SOURCE);
        envelope.put("id", UUID.randomUUID().toString());
        envelope.put("time", clock.instant().toString());
        envelope.put("subject", subject);
        envelope.put("datacontenttype", "application/json");
        envelope.put("tenantid", tenantId);
        envelope.put("action", action);
        envelope.put("data", data);
        return Collections.unmodifiableMap(envelope);
    }

    private void broadcastEvent(String tenantId, Map<String, Object> cloudEvent) {
        CopyOnWriteArrayList<SseEmitter> list = sseEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(String.valueOf(cloudEvent.get("id")))
                                .name(CLOUDEVENT_TYPE)
                                .data(cloudEvent));
            } catch (IOException ex) {
                list.remove(emitter);
            }
        }
    }

    private String computeCreatePayloadSha256(
            String documentId,
            String roomName,
            Map<String, Long> initialVector,
            List<PresenceUpdate> editors) {
        List<String> editorKeys = new ArrayList<>();
        for (PresenceUpdate p : editors) {
            editorKeys.add(
                    p.editorId() + ":" + p.displayName() + ":" + p.pageNumber() + ":" + p.status());
        }
        String canonical =
                documentId
                        + "|"
                        + roomName
                        + "|"
                        + serializeCanonicalJson(new TreeMap<>(initialVector))
                        + "|"
                        + String.join(",", editorKeys);
        return sha256Hex(canonical);
    }

    private String serializeCanonicalJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private static void validateVectorEntry(String clientId, Long clockValue) {
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("State vector clientId must not be blank");
        }
        if (clockValue == null || clockValue < 0L) {
            throw new IllegalArgumentException(
                    "State vector Lamport clock must be non-negative for client " + clientId);
        }
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
