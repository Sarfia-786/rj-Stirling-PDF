package stirling.software.SPDF.highthroughput;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.google.protobuf.ByteString;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import stirling.software.SPDF.highthroughput.HighThroughputModels.AuditTransition;
import stirling.software.SPDF.highthroughput.HighThroughputModels.CheckpointUpdateRequest;
import stirling.software.SPDF.highthroughput.HighThroughputModels.DagNode;
import stirling.software.SPDF.highthroughput.HighThroughputModels.ExecutePipelineRequest;
import stirling.software.SPDF.highthroughput.HighThroughputModels.OpDefinition;
import stirling.software.SPDF.highthroughput.HighThroughputModels.SidecarJobRecord;
import stirling.software.SPDF.highthroughput.HighThroughputModels.TenantUsageSnapshot;

import stirling.software.SPDF.highthroughput.sidecar.v1.ExecutePdfRequest;
import stirling.software.SPDF.highthroughput.sidecar.v1.PdfStep;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class HighThroughputSidecarService {

    private static final String QUEUED_EXECUTION_PREFIX = "r43-internal-queued-";
    private static final int MAX_DAG_NODES = 64;
    private static final int MAX_DAG_DEPENDENCIES_PER_NODE = 16;
    private static final int MAX_DAG_EDGES = 256;
    private static final Set<String> LOCAL_OPERATIONS =
            Set.of("rotate-pages", "strip-metadata", "remove-pages", "crop-pages");

    public static final String EVENT_TYPE =
            "com.signet.r43.high_throughput_50_pdf_ops_grpc_sidecar.v1";
    private static final String GENESIS_HASH = "0".repeat(64);
    private static final String HMAC_ALG = "HmacSHA256";
    private static final Set<String> VALID_TARGET_STATES =
            Set.of("CHECKPOINTED", "COMPLETED", "CANCELLED", "ARCHIVED");

    private final HighThroughputRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;
    private final HighThroughputGrpcClient sidecar;
    private final Map<String, OpDefinition> catalog;
    private final Set<String> degradedTenants = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, UsageCounters> usageByTenant =
            new ConcurrentHashMap<>();

    private static final class UsageCounters {
        final AtomicLong jobs = new AtomicLong();
        final AtomicLong nodes = new AtomicLong();
        final AtomicLong degraded = new AtomicLong();
        final AtomicLong bytes = new AtomicLong();
    }

    @Autowired
    public HighThroughputSidecarService(
            HighThroughputRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r43.f01.hmac-secret:}") String configuredSecret,
            ObjectProvider<HighThroughputGrpcClient> sidecar) {
        this(repository, objectMapper, deriveKey(configuredSecret), sidecar.getIfAvailable());
    }

    public HighThroughputSidecarService(
            HighThroughputRepository repository, ObjectMapper objectMapper, byte[] hmacKey) {
        this(repository, objectMapper, hmacKey, null);
    }

    HighThroughputSidecarService(
            HighThroughputRepository repository,
            ObjectMapper objectMapper,
            byte[] hmacKey,
            HighThroughputGrpcClient sidecar) {
        this.sidecar = sidecar;
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.catalog = buildFiftyPlusCatalog();
    }

    public List<OpDefinition> listCatalog() {
        return List.copyOf(catalog.values());
    }

    public boolean isTenantDegraded(String tenantId) {
        return tenantId != null && degradedTenants.contains(tenantId);
    }

    public void setTenantDegradedMode(String tenantId, boolean enabled) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (enabled) {
            degradedTenants.add(tenantId);
        } else {
            degradedTenants.remove(tenantId);
        }
    }

    public SidecarJobRecord executePipeline(
            String tenantId, String idempotencyKey, ExecutePipelineRequest request) {
        String key = idempotencyKey == null ? null : idempotencyKey.trim();
        if (key != null && key.startsWith(QUEUED_EXECUTION_PREFIX)) {
            throw new IllegalArgumentException("Idempotency-Key uses a reserved prefix");
        }
        return execute(tenantId, key, request, (completed, total) -> {});
    }

    @FunctionalInterface
    interface ProgressListener {
        void update(int completed, int total);
    }

    SidecarJobRecord executeQueuedPipeline(
            String tenantId,
            String queueId,
            ExecutePipelineRequest request,
            ProgressListener progress) {
        return execute(tenantId, QUEUED_EXECUTION_PREFIX + queueId, request, progress);
    }

    private SidecarJobRecord execute(
            String tenantId,
            String idempotencyKey,
            ExecutePipelineRequest request,
            ProgressListener progress) {
        long startNanos = System.nanoTime();
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }

        List<DagNode> nodes = resolveDagNodes(request);
        List<String> topoOrder = compileAndValidateDag(nodes);
        String payloadSha256 = sha256Hex(canonicalPayload(request, topoOrder));

        Optional<SidecarJobRecord> existing =
                repository.findByTenantAndIdempotencyKey(tenantId, idempotencyKey);
        if (existing.isPresent()) {
            SidecarJobRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new HighThroughputRepository.ConflictException(
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a divergent payload for this tenant");
            }
            progress.update(topoOrder.size(), topoOrder.size());
            return prev;
        }

        progress.update(0, topoOrder.size());
        byte[] inputPdfBytes = decodePdfBytes(request.pdfBase64());
        boolean degraded = isTenantDegraded(tenantId);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("catalogSize", catalog.size());
        summary.put("nodeCount", topoOrder.size());
        summary.put("executionOrder", topoOrder);
        byte[] outputBytes = null;
        if (!degraded
                && sidecar != null
                && request.pdfBase64() != null
                && !request.pdfBase64().isBlank()
                && nodes.stream()
                        .allMatch(
                                n ->
                                        n.opId().equals("rotate-pages")
                                                || n.opId().equals("strip-metadata"))) {
            try {
                outputBytes =
                        executeSidecar(
                                tenantId, idempotencyKey, inputPdfBytes, nodes, topoOrder, summary);
                progress.update(topoOrder.size(), topoOrder.size());
                summary.put("mode", "GRPC_SIDECAR_PRIMARY");
            } catch (StatusRuntimeException error) {
                var code = error.getStatus().getCode();
                if (code != Status.Code.DEADLINE_EXCEEDED
                        && code != Status.Code.RESOURCE_EXHAUSTED) {
                    throw new IllegalStateException("PDF sidecar rejected the request: " + code);
                }
                degraded = true;
                summary.put("fallbackReason", "PDF sidecar was busy or exceeded its deadline");
            }
        }
        if (outputBytes == null) {
            summary.put("mode", degraded ? "SES2_OFFLINE_FALLBACK" : "PDFBOX_LOCAL");
            if (degraded) {
                summary.putIfAbsent(
                        "fallbackReason", "Per-tenant SES-2 deterministic offline fallback active");
            }
            outputBytes = executePdfOps(inputPdfBytes, nodes, topoOrder, summary, progress);
        }

        String outputSha256 = sha256Hex(outputBytes);
        String outputHmac = hmacSha256Hex(tenantId + "|" + outputSha256);
        String recordId = "r43f01_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();

        String receivedHash =
                chainChecksum(GENESIS_HASH, recordId, tenantId, 1, "RECEIVED", payloadSha256);
        AuditTransition t1 =
                new AuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        1,
                        "RECEIVED",
                        GENESIS_HASH,
                        receivedHash,
                        EVENT_TYPE,
                        now);

        String finalState = degraded ? "COMPLETED_DEGRADED" : "COMPLETED";
        String doneHash =
                chainChecksum(receivedHash, recordId, tenantId, 2, finalState, outputSha256);
        AuditTransition t2 =
                new AuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        2,
                        finalState,
                        receivedHash,
                        doneHash,
                        EVENT_TYPE,
                        now);

        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        String primaryOp =
                (request.operationId() != null && !request.operationId().isBlank())
                        ? request.operationId().trim()
                        : nodes.getFirst().opId();

        SidecarJobRecord candidate =
                new SidecarJobRecord(
                        recordId,
                        tenantId,
                        idempotencyKey.trim(),
                        payloadSha256,
                        primaryOp,
                        finalState,
                        1L,
                        topoOrder,
                        Collections.unmodifiableMap(summary),
                        outputSha256,
                        outputHmac,
                        doneHash,
                        degraded,
                        latencyMs,
                        now,
                        now,
                        List.of(t1, t2));

        SidecarJobRecord saved = repository.insertIdempotent(candidate, outputBytes);
        if (saved.id().equals(recordId)) {
            UsageCounters counters =
                    usageByTenant.computeIfAbsent(tenantId, k -> new UsageCounters());
            counters.jobs.incrementAndGet();
            counters.nodes.addAndGet(topoOrder.size());
            if (degraded) {
                counters.degraded.incrementAndGet();
            }
            counters.bytes.addAndGet(inputPdfBytes.length + outputBytes.length);
        }
        return saved;
    }

    private byte[] executeSidecar(
            String tenantId,
            String key,
            byte[] input,
            List<DagNode> nodes,
            List<String> order,
            Map<String, Object> summary) {
        Map<String, DagNode> byId = new LinkedHashMap<>();
        nodes.forEach(node -> byId.put(node.nodeId(), node));
        var request =
                ExecutePdfRequest.newBuilder()
                        .setTenantId(tenantId)
                        .setIdempotencyKey(key)
                        .setPdf(ByteString.copyFrom(input));
        for (String id : order) {
            DagNode node = byId.get(id);
            byte[] params =
                    objectMapper.writeValueAsBytes(
                            node.params() == null ? Map.of() : node.params());
            request.addSteps(
                    PdfStep.newBuilder()
                            .setId(id)
                            .setOperation(node.opId())
                            .setParametersJson(ByteString.copyFrom(params)));
        }
        byte[] bytes = sidecar.execute(request.build()).toByteArray();
        try (var pdf = Loader.loadPDF(bytes)) {
            if (pdf.getNumberOfPages() == 0) {
                throw new IllegalStateException("PDF sidecar returned a document without pages");
            }
            summary.put("pageCount", pdf.getNumberOfPages());
            summary.put("executedOps", order.stream().map(id -> byId.get(id).opId()).toList());
        } catch (IOException error) {
            throw new IllegalStateException("PDF sidecar returned an unreadable document");
        }
        return bytes;
    }

    String submissionFingerprint(ExecutePipelineRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        List<String> order = compileAndValidateDag(resolveDagNodes(request));
        return sha256Hex(canonicalPayload(request, order));
    }

    public Optional<SidecarJobRecord> getJob(String tenantId, String recordId) {
        return repository.findByTenantAndId(tenantId, recordId);
    }

    public Optional<byte[]> getJobArtifact(String tenantId, String recordId) {
        return repository.findArtifactBytes(tenantId, recordId);
    }

    public Optional<SidecarJobRecord> updateCheckpoint(
            String tenantId, String recordId, CheckpointUpdateRequest req) {
        if (req == null
                || req.targetState() == null
                || !VALID_TARGET_STATES.contains(req.targetState())) {
            throw new IllegalArgumentException("targetState must be one of " + VALID_TARGET_STATES);
        }
        Optional<SidecarJobRecord> existingOpt = repository.findByTenantAndId(tenantId, recordId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        SidecarJobRecord current = existingOpt.get();
        int nextSeq = current.auditTrail().size() + 1;
        Instant now = Instant.now();
        String nextHash =
                chainChecksum(
                        current.auditChecksum(),
                        recordId,
                        tenantId,
                        nextSeq,
                        req.targetState(),
                        req.reason() == null ? "" : req.reason());
        AuditTransition transition =
                new AuditTransition(
                        UUID.randomUUID().toString(),
                        recordId,
                        tenantId,
                        nextSeq,
                        req.targetState(),
                        current.auditChecksum(),
                        nextHash,
                        EVENT_TYPE,
                        now);
        return repository.updateWithOptimisticLock(
                tenantId,
                recordId,
                req.expectedVersion(),
                req.targetState(),
                nextHash,
                transition,
                now);
    }

    public boolean deleteJob(String tenantId, String recordId) {
        return repository.deleteCascade(tenantId, recordId);
    }

    public TenantUsageSnapshot getUsage(String tenantId) {
        UsageCounters c = usageByTenant.get(tenantId);
        return new TenantUsageSnapshot(
                tenantId,
                c == null ? 0L : c.jobs.get(),
                c == null ? 0L : c.nodes.get(),
                c == null ? 0L : c.degraded.get(),
                c == null ? 0L : c.bytes.get(),
                isTenantDegraded(tenantId));
    }

    public boolean verifyOutputHmac(String tenantId, String outputSha256, String candidateHmac) {
        if (tenantId == null || outputSha256 == null || candidateHmac == null) {
            return false;
        }
        String expected = hmacSha256Hex(tenantId + "|" + outputSha256);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                candidateHmac.getBytes(StandardCharsets.UTF_8));
    }

    private List<DagNode> resolveDagNodes(ExecutePipelineRequest request) {
        if (request.dag() != null) {
            if (request.operationId() != null) {
                throw new IllegalArgumentException("Specify operationId or dag, not both");
            }
            if (request.dag().isEmpty()) {
                throw new IllegalArgumentException("dag must contain at least one node");
            }
            return request.dag();
        }
        if (request.operationId() == null || request.operationId().isBlank()) {
            throw new IllegalArgumentException("Either operationId or non-empty dag is required");
        }
        return List.of(
                new DagNode(
                        "step-1",
                        request.operationId().trim(),
                        List.of(),
                        request.options() == null ? Map.of() : request.options()));
    }

    private List<String> compileAndValidateDag(List<DagNode> nodes) {
        if (nodes.size() > MAX_DAG_NODES) {
            throw new IllegalArgumentException("dag must not exceed " + MAX_DAG_NODES + " nodes");
        }
        Map<String, DagNode> byId = new LinkedHashMap<>();
        for (DagNode node : nodes) {
            if (node == null || node.nodeId() == null || node.nodeId().isBlank()) {
                throw new IllegalArgumentException("Every DAG node requires a non-blank nodeId");
            }
            if (node.opId() == null || !catalog.containsKey(node.opId())) {
                throw new IllegalArgumentException("Unsupported PDF operation: " + node.opId());
            }
            if (byId.put(node.nodeId(), node) != null) {
                throw new IllegalArgumentException("Duplicate DAG nodeId: " + node.nodeId());
            }
        }

        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> adj = new LinkedHashMap<>();
        for (String id : byId.keySet()) {
            inDegree.put(id, 0);
            adj.put(id, new ArrayList<>());
        }

        int edgeCount = 0;
        for (DagNode node : nodes) {
            List<String> deps = node.dependsOn() == null ? List.of() : node.dependsOn();
            if (deps.size() > MAX_DAG_DEPENDENCIES_PER_NODE) {
                throw new IllegalArgumentException(
                        "Each DAG node must not exceed "
                                + MAX_DAG_DEPENDENCIES_PER_NODE
                                + " dependencies");
            }
            edgeCount += deps.size();
            if (edgeCount > MAX_DAG_EDGES) {
                throw new IllegalArgumentException(
                        "dag must not exceed " + MAX_DAG_EDGES + " edges");
            }
            Set<String> seen = new LinkedHashSet<>();
            for (String dep : deps) {
                if (!byId.containsKey(dep)) {
                    throw new IllegalArgumentException(
                            "DAG node " + node.nodeId() + " depends on unknown node " + dep);
                }
                if (dep.equals(node.nodeId())) {
                    throw new IllegalArgumentException(
                            "DAG cycle detected: self-dependency on " + dep);
                }
                if (!seen.add(dep)) {
                    throw new IllegalArgumentException(
                            "DAG node " + node.nodeId() + " repeats dependency " + dep);
                }
                adj.get(dep).add(node.nodeId());
                inDegree.put(node.nodeId(), inDegree.get(node.nodeId()) + 1);
            }
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
            }
        }

        List<String> order = new ArrayList<>(nodes.size());
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            order.add(cur);
            for (String next : adj.get(cur)) {
                int rem = inDegree.get(next) - 1;
                inDegree.put(next, rem);
                if (rem == 0) {
                    queue.add(next);
                }
            }
        }

        if (order.size() != nodes.size()) {
            throw new IllegalArgumentException("DAG cycle detected in PDF operation pipeline");
        }
        return List.copyOf(order);
    }

    private byte[] decodePdfBytes(String pdfBase64) {
        if (pdfBase64 == null || pdfBase64.isBlank()) {
            return createMinimalSinglePagePdf();
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(pdfBase64.trim());
            if (decoded.length < 5
                    || !new String(decoded, 0, 5, StandardCharsets.US_ASCII).startsWith("%PDF-")) {
                throw new IllegalArgumentException("Payload is not a valid PDF document");
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Invalid base64 PDF payload: " + ex.getMessage(), ex);
        }
    }

    private byte[] executePdfOps(
            byte[] inputPdfBytes,
            List<DagNode> nodes,
            List<String> topoOrder,
            Map<String, Object> summary,
            ProgressListener progress) {
        Map<String, DagNode> byId = new LinkedHashMap<>();
        for (DagNode n : nodes) {
            byId.put(n.nodeId(), n);
        }
        try (PDDocument doc = Loader.loadPDF(inputPdfBytes);
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            List<String> executedOps = new ArrayList<>();
            for (String nodeId : topoOrder) {
                DagNode node = byId.get(nodeId);
                executedOps.add(node.opId());
                if ("rotate-pages".equals(node.opId())) {
                    int angle = 90;
                    if (node.params() != null && node.params().get("angle") instanceof Number num) {
                        angle = num.intValue();
                    }
                    for (PDPage page : doc.getPages()) {
                        page.setRotation((page.getRotation() + angle) % 360);
                    }
                } else if ("strip-metadata".equals(node.opId())) {
                    doc.getDocumentInformation().setAuthor(null);
                    doc.getDocumentInformation().setTitle(null);
                    doc.getDocumentInformation().setSubject(null);
                } else if ("remove-pages".equals(node.opId())) {
                    removePages(doc, node.params());
                } else if ("crop-pages".equals(node.opId())) {
                    cropPages(doc, node.params());
                } else {
                    throw new IllegalArgumentException(
                            "PDF operation is not implemented by the local worker: " + node.opId());
                }
                progress.update(executedOps.size(), topoOrder.size());
            }
            doc.save(baos);
            summary.put("pageCount", doc.getNumberOfPages());
            summary.put("executedOps", executedOps);
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to parse or process PDF input", ex);
        }
    }

    private static void removePages(PDDocument doc, Map<String, Object> params) {
        int count = doc.getNumberOfPages();
        if (params == null
                || !(params.get("pageNumbers") instanceof List<?> numbers)
                || numbers.isEmpty()
                || numbers.size() >= count) {
            throw new IllegalArgumentException(
                    "pageNumbers must remove at least one but not all pages");
        }
        var indices = new TreeSet<Integer>(Collections.reverseOrder());
        for (Object value : numbers) {
            if (!(value instanceof Number n)) {
                throw new IllegalArgumentException(
                        "pageNumbers must contain 1-based integer page numbers");
            }
            double page = n.doubleValue();
            if (!Double.isFinite(page)
                    || page != Math.floor(page)
                    || page < 1
                    || page > count
                    || !indices.add((int) page - 1)) {
                throw new IllegalArgumentException(
                        "pageNumbers must contain distinct page numbers in range");
            }
        }
        for (int index : indices) {
            doc.removePage(index);
        }
    }

    private static void cropPages(PDDocument doc, Map<String, Object> params) {
        float left = inset(params, "left");
        float right = inset(params, "right");
        float top = inset(params, "top");
        float bottom = inset(params, "bottom");
        if (left == 0 && right == 0 && top == 0 && bottom == 0) {
            throw new IllegalArgumentException("Specify at least one positive crop inset");
        }
        for (PDPage page : doc.getPages()) {
            PDRectangle box = page.getCropBox();
            float x = box.getLowerLeftX() + left;
            float y = box.getLowerLeftY() + bottom;
            float width = box.getUpperRightX() - right - x;
            float height = box.getUpperRightY() - top - y;
            if (!Float.isFinite(width) || !Float.isFinite(height) || width <= 0 || height <= 0) {
                throw new IllegalArgumentException("Crop insets must leave a positive page area");
            }
            page.setCropBox(new PDRectangle(x, y, width, height));
        }
    }

    private static float inset(Map<String, Object> params, String key) {
        Object value = params == null ? null : params.get(key);
        if (value == null) {
            return 0;
        }
        if (!(value instanceof Number n)
                || !Float.isFinite(n.floatValue())
                || n.doubleValue() < 0) {
            throw new IllegalArgumentException(
                    "Crop inset " + key + " must be finite and nonnegative");
        }
        return n.floatValue();
    }

    private static byte[] createMinimalSinglePagePdf() {
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.save(baos);
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to synthesize default PDF", ex);
        }
    }

    private String canonicalPayload(ExecutePipelineRequest request, List<String> topoOrder) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("operationId", request.operationId() == null ? "" : request.operationId());
        canonical.put("topoOrder", topoOrder);
        canonical.put("dag", request.dag() == null ? List.of() : request.dag());
        canonical.put("pdfBase64", request.pdfBase64() == null ? "" : request.pdfBase64());
        canonical.put(
                "options", request.options() == null ? Map.of() : new TreeMap<>(request.options()));
        try {
            return objectMapper.writeValueAsString(canonical);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to canonicalize R43-F01 payload", ex);
        }
    }

    private static String chainChecksum(
            String prevHash,
            String recordId,
            String tenantId,
            int seqNo,
            String state,
            String detail) {
        String material =
                prevHash + "|" + recordId + "|" + tenantId + "|" + seqNo + "|" + state + "|"
                        + detail;
        return sha256Hex(material);
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            return toHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String sha256Hex(String input) {
        return sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] input) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] deriveKey(String configuredSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredSecret.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    private static Map<String, OpDefinition> buildFiftyPlusCatalog() {
        String[][] ops = {
            {"merge-pdfs", "general"},
            {"split-pages", "general"},
            {"rotate-pages", "general"},
            {"rearrange-pages", "general"},
            {"remove-pages", "general"},
            {"scale-pages", "general"},
            {"crop-pages", "general"},
            {"split-by-size-or-count", "general"},
            {"overlay-pdfs", "general"},
            {"split-pdf-by-sections", "general"},
            {"compress-pdf", "misc"},
            {"repair-pdf", "misc"},
            {"flatten-pdf", "misc"},
            {"extract-images", "misc"},
            {"extract-image-scans", "misc"},
            {"remove-blank-pages", "misc"},
            {"auto-split-pdf", "misc"},
            {"auto-rename", "misc"},
            {"add-page-numbers", "misc"},
            {"add-stamp", "misc"},
            {"add-image", "misc"},
            {"print-file", "misc"},
            {"ocr-pdf", "ocr"},
            {"ocr-table-extract", "ocr"},
            {"ocr-layout-parse", "ocr"},
            {"add-password", "security"},
            {"remove-password", "security"},
            {"change-permissions", "security"},
            {"add-watermark", "security"},
            {"cert-sign", "security"},
            {"validate-signature", "security"},
            {"remove-cert-sign", "security"},
            {"sanitize-pdf", "security"},
            {"auto-redact", "security"},
            {"manual-redact", "security"},
            {"strip-metadata", "security"},
            {"pdf-to-img", "convert"},
            {"img-to-pdf", "convert"},
            {"pdf-to-word", "convert"},
            {"pdf-to-presentation", "convert"},
            {"pdf-to-text", "convert"},
            {"pdf-to-html", "convert"},
            {"pdf-to-xml", "convert"},
            {"pdf-to-csv", "convert"},
            {"pdf-to-markdown", "convert"},
            {"pdf-to-pdfa", "convert"},
            {"html-to-pdf", "convert"},
            {"markdown-to-pdf", "convert"},
            {"url-to-pdf", "convert"},
            {"file-to-pdf", "convert"},
            {"get-info-on-pdf", "analysis"},
            {"page-count", "analysis"},
            {"page-dimensions", "analysis"},
            {"form-fields-extract", "analysis"}
        };
        Map<String, OpDefinition> map = new LinkedHashMap<>();
        for (String[] op : ops) {
            map.put(
                    op[0],
                    new OpDefinition(
                            op[0],
                            op[1],
                            "contracts.pdf.ops.http.v1",
                            "stirling.r43.PdfOpsSidecar/" + op[0],
                            LOCAL_OPERATIONS.contains(op[0])));
        }
        return Collections.unmodifiableMap(map);
    }
}
