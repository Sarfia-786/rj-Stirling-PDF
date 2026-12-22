package stirling.software.SPDF.visualbuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.visualbuilder.VisualBuilderModels.ApplyDeltaRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.CreatePipelineRequest;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.DegradedModeResponse;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineAuditEntry;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineDag;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineDelta;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineEdge;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineEventEnvelope;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineNode;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineRecord;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.PipelineUsageSummary;
import stirling.software.SPDF.visualbuilder.VisualBuilderModels.StoredPipelineRow;
import stirling.software.SPDF.visualbuilder.VisualBuilderRepository.IdempotencyConstraintException;
import stirling.software.SPDF.visualbuilder.VisualBuilderRepository.OptimisticLockConflictException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Domain service for Feature R43-F03 (Visual Drag-and-Drop Pipeline Builder) providing Lamport
 * clock conflict-free delta reconciliation, DAG cycle detection, deterministic snapshot compaction,
 * SHA-256/HMAC-SHA256 audit chains, per-tenant degraded mode, usage accounting, and SSE events.
 */
@Service
public class VisualBuilderService {

    public static final String EVENT_TYPE =
            "com.signet.r43.visual_drag_and_drop_pipeline_builder.v1";

    private static final String GENESIS_CHECKSUM =
            "0000000000000000000000000000000000000000000000000000000000000000";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final long SSE_TIMEOUT_MS = 300_000L;
    private static final int MAX_RECENT_EVENTS_PER_PIPELINE = 64;

    private final VisualBuilderRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] auditHmacKey;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, TenantUsageCounters> usageByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByPipeline =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<PipelineEventEnvelope>>
            recentEventsByPipeline = new ConcurrentHashMap<>();

    public record CreatePipelineResult(PipelineRecord record, boolean replayed) {}

    public static final class PipelineNotFoundException extends RuntimeException {
        public PipelineNotFoundException(String message) {
            super(message);
        }
    }

    public static final class CrossTenantAccessException extends RuntimeException {
        public CrossTenantAccessException(String message) {
            super(message);
        }
    }

    public static final class PipelineConflictException extends RuntimeException {
        private final String errorCode;

        public PipelineConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    private static final class TenantUsageCounters {
        final AtomicLong pipelinesCreated = new AtomicLong();
        final AtomicLong deltasApplied = new AtomicLong();
        final AtomicLong compactions = new AtomicLong();
        final AtomicLong deletes = new AtomicLong();
        final AtomicLong degradedFallbacks = new AtomicLong();
    }

    @Autowired
    public VisualBuilderService(
            VisualBuilderRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.auth.hmac-secret:}") String configuredSecret) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.auditHmacKey = resolveHmacKey(configuredSecret);
    }

    public VisualBuilderService(VisualBuilderRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, "visual-builder-f03-default-audit-key");
    }

    public CreatePipelineResult createPipeline(
            String tenantId, String idempotencyKey, CreatePipelineRequest request) {
        long startNanos = System.nanoTime();
        requireNonBlank(tenantId, "tenantId");
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        String normalizedName =
                request.name().isBlank() ? "Untitled Pipeline" : request.name().trim();
        String resolvedKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "idem-" + UUID.randomUUID()
                        : idempotencyKey.trim();

        List<PipelineNode> canonicalNodes = canonicalizeNodes(request.nodes());
        List<PipelineEdge> canonicalEdges = canonicalizeEdges(request.edges());
        validateDag(canonicalNodes, canonicalEdges);

        PipelineDag canonicalDag =
                new PipelineDag(
                        normalizedName,
                        canonicalNodes,
                        canonicalEdges,
                        canonicalizeMap(request.metadata()));
        String dagJson = toJson(canonicalDag);
        String payloadSha256 = sha256Hex(dagJson);

        Optional<StoredPipelineRow> existingOpt =
                repository.findByTenantAndIdempotencyKey(tenantId, resolvedKey);
        if (existingOpt.isPresent()) {
            StoredPipelineRow existing = existingOpt.get();
            if (constantTimeEquals(existing.payloadSha256(), payloadSha256)) {
                return new CreatePipelineResult(toRecord(existing), true);
            }
            throw new PipelineConflictException(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency key already bound to a different pipeline payload");
        }

        boolean degraded = isDegradedMode(tenantId);
        Instant now = Instant.now();
        String pipelineId = "pipe_" + UUID.randomUUID().toString().replace("-", "");
        String snapshotJson = degraded ? buildDegradedSnapshotJson(canonicalDag) : dagJson;
        String auditChecksum =
                computeAuditChecksum(
                        pipelineId, tenantId, 1L, "CREATED", GENESIS_CHECKSUM, payloadSha256);
        long latencyMs = elapsedMillis(startNanos);

        StoredPipelineRow row =
                new StoredPipelineRow(
                        pipelineId,
                        tenantId,
                        resolvedKey,
                        payloadSha256,
                        "ACTIVE",
                        1L,
                        1L,
                        dagJson,
                        snapshotJson,
                        auditChecksum,
                        degraded,
                        latencyMs,
                        null,
                        now,
                        now);

        PipelineAuditEntry audit =
                new PipelineAuditEntry(
                        "aud_" + UUID.randomUUID().toString().replace("-", ""),
                        pipelineId,
                        tenantId,
                        1L,
                        "CREATED",
                        GENESIS_CHECKSUM,
                        auditChecksum,
                        now);

        try {
            repository.insert(row, audit);
        } catch (IdempotencyConstraintException ex) {
            Optional<StoredPipelineRow> raceExisting =
                    repository.findByTenantAndIdempotencyKey(tenantId, resolvedKey);
            if (raceExisting.isPresent()
                    && constantTimeEquals(raceExisting.get().payloadSha256(), payloadSha256)) {
                return new CreatePipelineResult(toRecord(raceExisting.get()), true);
            }
            throw new PipelineConflictException(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency key already bound to a different pipeline payload");
        }

        TenantUsageCounters counters = countersFor(tenantId);
        counters.pipelinesCreated.incrementAndGet();
        if (degraded) {
            counters.degradedFallbacks.incrementAndGet();
        }

        PipelineRecord created = toRecord(row);
        emitEvent(created);
        return new CreatePipelineResult(created, false);
    }

    public PipelineRecord getPipeline(String tenantId, String pipelineId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(pipelineId, "pipelineId");
        StoredPipelineRow row = requireOwnedRow(tenantId, pipelineId);
        return toRecord(row);
    }

    public PipelineRecord applyDeltas(
            String tenantId, String pipelineId, ApplyDeltaRequest request) {
        long startNanos = System.nanoTime();
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(pipelineId, "pipelineId");
        if (request == null || request.expectedVersion() == null) {
            throw new IllegalArgumentException("expectedVersion is required for delta updates");
        }
        if (request.deltas().isEmpty()) {
            throw new IllegalArgumentException("At least one delta is required");
        }

        StoredPipelineRow current = requireOwnedRow(tenantId, pipelineId);
        if (current.version() != request.expectedVersion()) {
            throw new PipelineConflictException(
                    "VERSION_CONFLICT",
                    "Stale expectedVersion "
                            + request.expectedVersion()
                            + "; current version is "
                            + current.version());
        }

        PipelineDag currentDag = parseDag(current.dagJson());
        Map<String, PipelineNode> nodeMap = new LinkedHashMap<>();
        for (PipelineNode node : currentDag.nodes()) {
            nodeMap.put(node.nodeId(), node);
        }
        Map<String, PipelineEdge> edgeMap = new LinkedHashMap<>();
        for (PipelineEdge edge : currentDag.edges()) {
            edgeMap.put(edge.edgeId(), edge);
        }

        List<PipelineDelta> orderedDeltas =
                request.deltas().stream()
                        .sorted(
                                Comparator.comparingLong(PipelineDelta::lamportClock)
                                        .thenComparing(PipelineDelta::deltaId))
                        .toList();

        long maxLamport = current.lamportClock();
        for (PipelineDelta delta : orderedDeltas) {
            if (delta.lamportClock() > maxLamport) {
                maxLamport = delta.lamportClock();
            }
            applySingleDelta(delta, nodeMap, edgeMap);
        }

        List<PipelineNode> nextNodes = canonicalizeNodes(new ArrayList<>(nodeMap.values()));
        List<PipelineEdge> nextEdges = canonicalizeEdges(new ArrayList<>(edgeMap.values()));
        validateDag(nextNodes, nextEdges);

        PipelineDag nextDag =
                new PipelineDag(currentDag.name(), nextNodes, nextEdges, currentDag.metadata());
        String dagJson = toJson(nextDag);
        String dagHash = sha256Hex(dagJson);
        boolean degraded = isDegradedMode(tenantId);
        long nextVersion = current.version() + 1L;
        long nextLamport = maxLamport + 1L;
        String snapshotJson =
                degraded ? buildDegradedSnapshotJson(nextDag) : current.snapshotJson();
        String nextChecksum =
                computeAuditChecksum(
                        pipelineId,
                        tenantId,
                        nextVersion,
                        "DELTA_APPLIED",
                        current.auditChecksum(),
                        dagHash);
        Instant now = Instant.now();
        long latencyMs = elapsedMillis(startNanos);

        StoredPipelineRow updatedRow =
                new StoredPipelineRow(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.payloadSha256(),
                        "ACTIVE",
                        nextVersion,
                        nextLamport,
                        dagJson,
                        snapshotJson,
                        nextChecksum,
                        degraded,
                        latencyMs,
                        null,
                        current.createdAt(),
                        now);

        PipelineAuditEntry audit =
                new PipelineAuditEntry(
                        "aud_" + UUID.randomUUID().toString().replace("-", ""),
                        pipelineId,
                        tenantId,
                        nextVersion,
                        "DELTA_APPLIED",
                        current.auditChecksum(),
                        nextChecksum,
                        now);

        try {
            repository.updateWithOptimisticLock(updatedRow, request.expectedVersion(), audit);
        } catch (OptimisticLockConflictException ex) {
            throw new PipelineConflictException("VERSION_CONFLICT", ex.getMessage());
        }

        TenantUsageCounters counters = countersFor(tenantId);
        counters.deltasApplied.addAndGet(orderedDeltas.size());
        if (degraded) {
            counters.degradedFallbacks.incrementAndGet();
        }

        PipelineRecord record = toRecord(updatedRow);
        emitEvent(record);
        return record;
    }

    public PipelineRecord compactPipeline(
            String tenantId, String pipelineId, Long expectedVersion) {
        long startNanos = System.nanoTime();
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(pipelineId, "pipelineId");

        StoredPipelineRow current = requireOwnedRow(tenantId, pipelineId);
        long lockVersion = expectedVersion == null ? current.version() : expectedVersion;
        if (current.version() != lockVersion) {
            throw new PipelineConflictException(
                    "VERSION_CONFLICT",
                    "Stale expectedVersion "
                            + lockVersion
                            + "; current version is "
                            + current.version());
        }

        PipelineDag currentDag = parseDag(current.dagJson());
        List<PipelineNode> sortedNodes = canonicalizeNodes(currentDag.nodes());
        List<PipelineEdge> sortedEdges = canonicalizeEdges(currentDag.edges());
        validateDag(sortedNodes, sortedEdges);

        PipelineDag canonicalDag =
                new PipelineDag(
                        currentDag.name(),
                        sortedNodes,
                        sortedEdges,
                        canonicalizeMap(currentDag.metadata()));
        boolean degraded = isDegradedMode(tenantId);
        String canonicalJson = toJson(canonicalDag);
        String snapshotJson = degraded ? buildDegradedSnapshotJson(canonicalDag) : canonicalJson;
        String snapshotSha256 = sha256Hex(snapshotJson);

        long nextVersion = current.version() + 1L;
        long nextLamport = current.lamportClock() + 1L;
        String nextChecksum =
                computeAuditChecksum(
                        pipelineId,
                        tenantId,
                        nextVersion,
                        "COMPACTED",
                        current.auditChecksum(),
                        snapshotSha256);
        Instant now = Instant.now();
        long latencyMs = elapsedMillis(startNanos);

        StoredPipelineRow updatedRow =
                new StoredPipelineRow(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        current.payloadSha256(),
                        "COMPACTED",
                        nextVersion,
                        nextLamport,
                        canonicalJson,
                        snapshotJson,
                        nextChecksum,
                        degraded,
                        latencyMs,
                        null,
                        current.createdAt(),
                        now);

        PipelineAuditEntry audit =
                new PipelineAuditEntry(
                        "aud_" + UUID.randomUUID().toString().replace("-", ""),
                        pipelineId,
                        tenantId,
                        nextVersion,
                        "COMPACTED",
                        current.auditChecksum(),
                        nextChecksum,
                        now);

        try {
            repository.updateWithOptimisticLock(updatedRow, lockVersion, audit);
        } catch (OptimisticLockConflictException ex) {
            throw new PipelineConflictException("VERSION_CONFLICT", ex.getMessage());
        }

        TenantUsageCounters counters = countersFor(tenantId);
        counters.compactions.incrementAndGet();
        if (degraded) {
            counters.degradedFallbacks.incrementAndGet();
        }

        PipelineRecord record = toRecord(updatedRow);
        emitEvent(record);
        return record;
    }

    public void deletePipeline(String tenantId, String pipelineId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(pipelineId, "pipelineId");
        StoredPipelineRow existing = requireOwnedRow(tenantId, pipelineId);
        boolean deleted = repository.deleteCascade(tenantId, pipelineId);
        if (!deleted) {
            throw new PipelineNotFoundException("Pipeline not found: " + pipelineId);
        }
        countersFor(tenantId).deletes.incrementAndGet();

        String streamKey = streamKey(tenantId, pipelineId);
        PipelineEventEnvelope deleteEnvelope =
                new PipelineEventEnvelope(
                        EVENT_TYPE,
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        pipelineId,
                        existing.version() + 1L,
                        existing.lamportClock() + 1L,
                        "DELETED",
                        existing.auditChecksum(),
                        isDegradedMode(tenantId),
                        0L,
                        Instant.now());
        broadcastAndCloseEmitters(streamKey, deleteEnvelope);
        recentEventsByPipeline.remove(streamKey);
    }

    public SseEmitter subscribe(String tenantId, String pipelineId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(pipelineId, "pipelineId");
        PipelineRecord current = getPipeline(tenantId, pipelineId);

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        String key = streamKey(tenantId, pipelineId);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByPipeline.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        PipelineEventEnvelope initialEvent =
                new PipelineEventEnvelope(
                        EVENT_TYPE,
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        current.tenantId(),
                        current.id(),
                        current.version(),
                        current.lamportClock(),
                        current.state(),
                        current.auditChecksum(),
                        current.degradedFallbackUsed(),
                        current.latencyMs(),
                        Instant.now());
        recordRecentEvent(key, initialEvent);
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(initialEvent.eventId())
                            .name(EVENT_TYPE)
                            .data(initialEvent, MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            list.remove(emitter);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public List<PipelineEventEnvelope> getRecentEvents(String tenantId, String pipelineId) {
        requireOwnedRow(tenantId, pipelineId);
        List<PipelineEventEnvelope> events =
                recentEventsByPipeline.get(streamKey(tenantId, pipelineId));
        return events == null ? List.of() : List.copyOf(events);
    }

    public List<PipelineAuditEntry> getAuditTrail(String tenantId, String pipelineId) {
        requireOwnedRow(tenantId, pipelineId);
        return repository.findAuditEntries(tenantId, pipelineId);
    }

    public boolean verifyAuditChain(String tenantId, String pipelineId) {
        StoredPipelineRow row = requireOwnedRow(tenantId, pipelineId);
        List<PipelineAuditEntry> entries = repository.findAuditEntries(tenantId, pipelineId);
        if (entries.isEmpty()) {
            return false;
        }
        String expectedPrev = GENESIS_CHECKSUM;
        long expectedSeq = 1L;
        for (PipelineAuditEntry entry : entries) {
            if (entry.seqNo() != expectedSeq) {
                return false;
            }
            if (!constantTimeEquals(entry.prevChecksum(), expectedPrev)) {
                return false;
            }
            if (entry.entryChecksum() == null || entry.entryChecksum().length() != 64) {
                return false;
            }
            expectedPrev = entry.entryChecksum();
            expectedSeq++;
        }
        return constantTimeEquals(expectedPrev, row.auditChecksum());
    }

    public PipelineUsageSummary getUsage(String tenantId) {
        requireNonBlank(tenantId, "tenantId");
        TenantUsageCounters counters = countersFor(tenantId);
        return new PipelineUsageSummary(
                tenantId,
                counters.pipelinesCreated.get(),
                repository.countActiveByTenant(tenantId),
                counters.deltasApplied.get(),
                counters.compactions.get(),
                counters.deletes.get(),
                counters.degradedFallbacks.get(),
                repository.countAuditByTenant(tenantId),
                isDegradedMode(tenantId),
                Instant.now());
    }

    public DegradedModeResponse setDegradedMode(String tenantId, boolean enabled) {
        requireNonBlank(tenantId, "tenantId");
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
        return new DegradedModeResponse(tenantId, isDegradedMode(tenantId), Instant.now());
    }

    public boolean isDegradedMode(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId);
    }

    private StoredPipelineRow requireOwnedRow(String tenantId, String pipelineId) {
        Optional<StoredPipelineRow> owned = repository.findById(tenantId, pipelineId);
        if (owned.isPresent()) {
            return owned.get();
        }
        Optional<String> ownerTenant = repository.findOwnerTenant(pipelineId);
        if (ownerTenant.isPresent() && !tenantId.equals(ownerTenant.get())) {
            throw new CrossTenantAccessException(
                    "Pipeline belongs to a different tenant and cannot be accessed");
        }
        throw new PipelineNotFoundException("Pipeline not found: " + pipelineId);
    }

    private void applySingleDelta(
            PipelineDelta delta,
            Map<String, PipelineNode> nodeMap,
            Map<String, PipelineEdge> edgeMap) {
        switch (delta.opType()) {
            case "UPSERT_NODE" -> {
                PipelineNode node = delta.node();
                if (node == null || node.nodeId().isBlank() || node.operation().isBlank()) {
                    throw new IllegalArgumentException(
                            "UPSERT_NODE delta requires node with non-blank nodeId and operation");
                }
                nodeMap.put(node.nodeId(), node);
            }
            case "REMOVE_NODE" -> {
                String targetNodeId =
                        !delta.targetId().isBlank()
                                ? delta.targetId()
                                : (delta.node() == null ? "" : delta.node().nodeId());
                if (targetNodeId.isBlank()) {
                    throw new IllegalArgumentException(
                            "REMOVE_NODE delta requires targetId or node.nodeId");
                }
                nodeMap.remove(targetNodeId);
                edgeMap.values()
                        .removeIf(
                                e ->
                                        targetNodeId.equals(e.sourceNodeId())
                                                || targetNodeId.equals(e.targetNodeId()));
            }
            case "ADD_EDGE" -> {
                PipelineEdge edge = delta.edge();
                if (edge == null
                        || edge.edgeId().isBlank()
                        || edge.sourceNodeId().isBlank()
                        || edge.targetNodeId().isBlank()) {
                    throw new IllegalArgumentException(
                            "ADD_EDGE delta requires edge with edgeId, sourceNodeId, and"
                                    + " targetNodeId");
                }
                edgeMap.put(edge.edgeId(), edge);
            }
            case "REMOVE_EDGE" -> {
                String targetEdgeId =
                        !delta.targetId().isBlank()
                                ? delta.targetId()
                                : (delta.edge() == null ? "" : delta.edge().edgeId());
                if (targetEdgeId.isBlank()) {
                    throw new IllegalArgumentException(
                            "REMOVE_EDGE delta requires targetId or edge.edgeId");
                }
                edgeMap.remove(targetEdgeId);
            }
            default ->
                    throw new IllegalArgumentException(
                            "Unsupported delta opType: " + delta.opType());
        }
    }

    private void validateDag(List<PipelineNode> nodes, List<PipelineEdge> edges) {
        Set<String> nodeIds = new HashSet<>();
        for (PipelineNode node : nodes) {
            if (node == null || node.nodeId().isBlank()) {
                throw new IllegalArgumentException("Every pipeline node must have a nodeId");
            }
            if (node.operation().isBlank()) {
                throw new IllegalArgumentException(
                        "Pipeline node " + node.nodeId() + " must declare a non-blank operation");
            }
            if (!nodeIds.add(node.nodeId())) {
                throw new IllegalArgumentException(
                        "Duplicate nodeId in pipeline: " + node.nodeId());
            }
        }

        Map<String, List<String>> adjacency = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (String nodeId : nodeIds) {
            adjacency.put(nodeId, new ArrayList<>());
            inDegree.put(nodeId, 0);
        }

        Set<String> edgeIds = new HashSet<>();
        for (PipelineEdge edge : edges) {
            if (edge == null || edge.edgeId().isBlank()) {
                throw new IllegalArgumentException("Every pipeline edge must have an edgeId");
            }
            if (!edgeIds.add(edge.edgeId())) {
                throw new IllegalArgumentException(
                        "Duplicate edgeId in pipeline: " + edge.edgeId());
            }
            if (!nodeIds.contains(edge.sourceNodeId()) || !nodeIds.contains(edge.targetNodeId())) {
                throw new IllegalArgumentException(
                        "Edge "
                                + edge.edgeId()
                                + " references unknown node ("
                                + edge.sourceNodeId()
                                + " -> "
                                + edge.targetNodeId()
                                + ")");
            }
            if (edge.sourceNodeId().equals(edge.targetNodeId())) {
                throw new IllegalArgumentException(
                        "Self-loop cycle detected on node " + edge.sourceNodeId());
            }
            adjacency.get(edge.sourceNodeId()).add(edge.targetNodeId());
            inDegree.merge(edge.targetNodeId(), 1, Integer::sum);
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.addLast(entry.getKey());
            }
        }

        int visited = 0;
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            visited++;
            for (String next : adjacency.get(current)) {
                int remaining = inDegree.merge(next, -1, Integer::sum);
                if (remaining == 0) {
                    queue.addLast(next);
                }
            }
        }

        if (visited != nodeIds.size()) {
            throw new IllegalArgumentException(
                    "Pipeline DAG contains a cycle and cannot be scheduled");
        }
    }

    private List<PipelineNode> canonicalizeNodes(List<PipelineNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        return nodes.stream()
                .map(
                        n ->
                                new PipelineNode(
                                        n.nodeId(),
                                        n.operation(),
                                        canonicalizeMap(n.config()),
                                        n.x(),
                                        n.y()))
                .sorted(Comparator.comparing(PipelineNode::nodeId))
                .toList();
    }

    private List<PipelineEdge> canonicalizeEdges(List<PipelineEdge> edges) {
        if (edges == null || edges.isEmpty()) {
            return List.of();
        }
        return edges.stream()
                .sorted(
                        Comparator.comparing(PipelineEdge::sourceNodeId)
                                .thenComparing(PipelineEdge::targetNodeId)
                                .thenComparing(PipelineEdge::edgeId))
                .toList();
    }

    private Map<String, Object> canonicalizeMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return Map.of();
        }
        TreeMap<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                Object val = entry.getValue();
                if (val instanceof Map<?, ?> nested) {
                    Map<String, Object> nestedStringMap = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> nestedEntry : nested.entrySet()) {
                        if (nestedEntry.getKey() != null) {
                            nestedStringMap.put(
                                    String.valueOf(nestedEntry.getKey()), nestedEntry.getValue());
                        }
                    }
                    sorted.put(entry.getKey(), canonicalizeMap(nestedStringMap));
                } else {
                    sorted.put(entry.getKey(), val);
                }
            }
        }
        return sorted;
    }

    private String buildDegradedSnapshotJson(PipelineDag dag) {
        Map<String, Object> compactFallback = new LinkedHashMap<>();
        compactFallback.put("mode", "DEGRADED_FALLBACK");
        compactFallback.put("name", dag.name());
        compactFallback.put("nodeCount", dag.nodes().size());
        compactFallback.put("edgeCount", dag.edges().size());
        compactFallback.put("nodeOrder", dag.nodes().stream().map(PipelineNode::nodeId).toList());
        return toJson(compactFallback);
    }

    private PipelineRecord toRecord(StoredPipelineRow row) {
        PipelineDag dag = parseDag(row.dagJson());
        return new PipelineRecord(
                row.id(),
                row.tenantId(),
                dag.name(),
                row.idempotencyKey(),
                row.payloadSha256(),
                row.state(),
                row.version(),
                row.lamportClock(),
                dag.nodes(),
                dag.edges(),
                row.snapshotJson(),
                row.auditChecksum(),
                row.degradedFallbackUsed(),
                row.latencyMs(),
                row.createdAt(),
                row.updatedAt());
    }

    private PipelineDag parseDag(String dagJson) {
        try {
            return objectMapper.readValue(dagJson, PipelineDag.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize stored pipeline DAG", ex);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize pipeline payload", ex);
        }
    }

    private void emitEvent(PipelineRecord record) {
        String key = streamKey(record.tenantId(), record.id());
        PipelineEventEnvelope envelope =
                new PipelineEventEnvelope(
                        EVENT_TYPE,
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        record.tenantId(),
                        record.id(),
                        record.version(),
                        record.lamportClock(),
                        record.state(),
                        record.auditChecksum(),
                        record.degradedFallbackUsed(),
                        record.latencyMs(),
                        Instant.now());
        recordRecentEvent(key, envelope);
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByPipeline.get(key);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(envelope.eventId())
                                .name(EVENT_TYPE)
                                .data(envelope, MediaType.APPLICATION_JSON));
            } catch (IOException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private void broadcastAndCloseEmitters(String key, PipelineEventEnvelope envelope) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByPipeline.remove(key);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(envelope.eventId())
                                .name(EVENT_TYPE)
                                .data(envelope, MediaType.APPLICATION_JSON));
                emitter.complete();
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
        }
    }

    private void recordRecentEvent(String key, PipelineEventEnvelope envelope) {
        CopyOnWriteArrayList<PipelineEventEnvelope> list =
                recentEventsByPipeline.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        list.add(envelope);
        while (list.size() > MAX_RECENT_EVENTS_PER_PIPELINE) {
            list.remove(0);
        }
    }

    private TenantUsageCounters countersFor(String tenantId) {
        return usageByTenant.computeIfAbsent(tenantId, k -> new TenantUsageCounters());
    }

    private String computeAuditChecksum(
            String recordId,
            String tenantId,
            long seqNo,
            String transitionState,
            String prevChecksum,
            String payloadSha256) {
        String material =
                recordId
                        + "|"
                        + tenantId
                        + "|"
                        + seqNo
                        + "|"
                        + transitionState
                        + "|"
                        + prevChecksum
                        + "|"
                        + payloadSha256;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(auditHmacKey, HMAC_ALG));
            byte[] hmacBytes = mac.doFinal(material.getBytes(StandardCharsets.UTF_8));
            return toHex(hmacBytes);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] resolveHmacKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static String streamKey(String tenantId, String pipelineId) {
        return tenantId + "::" + pipelineId;
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
    }
}
