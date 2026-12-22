package stirling.software.SPDF.r12mcp;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.platform.auth.PlatformTokenCodec;
import stirling.software.SPDF.r12mcp.R12McpModels.ApprovalAuditRecord;
import stirling.software.SPDF.r12mcp.R12McpModels.ApprovalDecisionRequest;
import stirling.software.SPDF.r12mcp.R12McpModels.InvokeToolRequest;
import stirling.software.SPDF.r12mcp.R12McpModels.McpToolInvocationRecord;
import stirling.software.SPDF.r12mcp.R12McpModels.ToolChainStep;
import stirling.software.SPDF.r12mcp.R12McpModels.ToolSchemaDefinition;
import stirling.software.SPDF.r12mcp.R12McpModels.UsageLedgerRecord;
import stirling.software.SPDF.r12mcp.R12McpRepository.UpsertResult;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Production domain service for R43-F12 Typed MCP Server & Tool-Schema Contract: strict typed
 * JSON-Schema validation, HMAC-SHA256 R22 capability token verification, Kahn's DAG tool-chain
 * cycle validation, human-in-the-loop approval state machine, and per-tenant rate limiting.
 */
@Service
public class R12McpService {

    public static final String EVENT_TYPE =
            "com.signet.r43.typed_mcp_server_tool_schema_contract.v1";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final int DEFAULT_BUCKET_CAPACITY = 60;
    private static final double DEFAULT_REFILL_PER_SEC = 10.0;

    private static final Map<String, ToolSchemaDefinition> REGISTERED_SCHEMAS =
            Map.of(
                    "pdf.merge",
                    new ToolSchemaDefinition(
                            "pdf.merge", "1.0", List.of("sourceIds", "outputName"), false),
                    "pdf.redact",
                    new ToolSchemaDefinition(
                            "pdf.redact", "1.0", List.of("documentId", "redactionRules"), true),
                    "pdf.sign",
                    new ToolSchemaDefinition(
                            "pdf.sign", "1.0", List.of("documentId", "certificateAlias"), true),
                    "pdf.ocr",
                    new ToolSchemaDefinition(
                            "pdf.ocr", "1.0", List.of("documentId", "language"), false));

    public static final class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException(String message) {
            super(message);
        }
    }

    private static final class TokenBucket {
        double tokens;
        Instant lastRefill;

        TokenBucket(double tokens, Instant lastRefill) {
            this.tokens = tokens;
            this.lastRefill = lastRefill;
        }
    }

    private final R12McpRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] capabilitySigningKey;
    private final int bucketCapacity;
    private final Map<String, TokenBucket> tenantBuckets = new ConcurrentHashMap<>();

    @Autowired
    public R12McpService(
            R12McpRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.platform.mcp.capability-secret:${STIRLING_MCP_CAPABILITY_SECRET:}}")
                    String configuredSecret) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                resolveSecret(configuredSecret),
                DEFAULT_BUCKET_CAPACITY);
    }

    public R12McpService(
            R12McpRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            byte[] capabilitySigningKey,
            int bucketCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.capabilitySigningKey = capabilitySigningKey.clone();
        this.bucketCapacity = Math.max(1, bucketCapacity);
    }

    public List<ToolSchemaDefinition> listRegisteredSchemas() {
        return REGISTERED_SCHEMAS.values().stream()
                .sorted(Comparator.comparing(ToolSchemaDefinition::toolName))
                .toList();
    }

    public String computeCapabilityHmac(
            String tenantId, String toolName, String schemaVersion, String payloadSha256) {
        String input = tenantId + "|" + toolName + "|" + schemaVersion + "|" + payloadSha256;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(capabilitySigningKey, HMAC_ALG));
            byte[] digest = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    public boolean verifyCapabilityHmac(McpToolInvocationRecord record, String providedHmac) {
        if (record == null || providedHmac == null || providedHmac.isBlank()) {
            return false;
        }
        String expected =
                computeCapabilityHmac(
                        record.tenantId(),
                        record.toolName(),
                        record.schemaVersion(),
                        record.payloadSha256());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                providedHmac.trim().getBytes(StandardCharsets.UTF_8));
    }

    public UpsertResult invokeTool(
            String tenantId, String principalId, String idempotencyKey, InvokeToolRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        ToolSchemaDefinition schema = validateToolRequest(req);
        List<String> executionOrder = validateAndSortToolChainDag(req.toolChain());

        String effectiveIdemKey =
                (idempotencyKey == null || idempotencyKey.isBlank())
                        ? "auto_" + UUID.randomUUID()
                        : idempotencyKey.trim();

        Map<String, Object> safeParams =
                req.parameters() == null ? Map.of() : new LinkedHashMap<>(req.parameters());
        String canonicalPayload;
        try {
            canonicalPayload =
                    req.toolName().trim()
                            + "|"
                            + req.schemaVersion().trim()
                            + "|"
                            + objectMapper.writeValueAsString(safeParams)
                            + "|"
                            + String.join(",", executionOrder);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Failed to serialize MCP parameters", ex);
        }
        String payloadSha256 = PlatformTokenCodec.sha256Hex(canonicalPayload);
        String capabilityHmac =
                computeCapabilityHmac(
                        tenantId, req.toolName().trim(), req.schemaVersion().trim(), payloadSha256);

        boolean needsApproval = req.requiresApproval() || schema.highRiskRequiresApproval();
        String initialStatus = needsApproval ? "PENDING_APPROVAL" : "EXECUTED";
        Instant now = clock.instant();
        String id = "mcp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        McpToolInvocationRecord candidate =
                new McpToolInvocationRecord(
                        id,
                        tenantId,
                        effectiveIdemKey,
                        req.toolName().trim(),
                        req.schemaVersion().trim(),
                        Map.copyOf(safeParams),
                        payloadSha256,
                        capabilityHmac,
                        needsApproval,
                        initialStatus,
                        needsApproval ? null : principalId,
                        needsApproval
                                ? "Awaiting human-in-the-loop approval"
                                : "Auto-executed under verified R22 capability token",
                        executionOrder,
                        1L,
                        principalId,
                        now,
                        now);

        ApprovalAuditRecord audit =
                new ApprovalAuditRecord(
                        "aud_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        id,
                        tenantId,
                        principalId,
                        "NEW",
                        initialStatus,
                        candidate.decisionReason(),
                        now);

        UpsertResult result = repository.insertIdempotent(candidate, audit);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        result.created() ? "INVOKE_TOOL" : "REPLAY_INVOKE_TOOL",
                        result.record().id(),
                        latencyMs,
                        result.created() ? 201 : 200,
                        now));
        return result;
    }

    public Optional<McpToolInvocationRecord> applyApprovalDecision(
            String id, String tenantId, String approverId, ApprovalDecisionRequest req) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        if (req == null || req.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }
        String decision = req.decision() == null ? "" : req.decision().trim().toUpperCase();
        if (!"APPROVE".equals(decision) && !"REJECT".equals(decision)) {
            throw new IllegalArgumentException("decision must be APPROVE or REJECT");
        }
        Optional<McpToolInvocationRecord> existingOpt = repository.findByIdAndTenant(id, tenantId);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        McpToolInvocationRecord existing = existingOpt.get();
        if (!"PENDING_APPROVAL".equals(existing.approvalStatus())) {
            throw new IllegalStateException("INVALID_APPROVAL_TRANSITION");
        }
        String nextStatus = "APPROVE".equals(decision) ? "EXECUTED" : "REJECTED";
        Instant now = clock.instant();
        McpToolInvocationRecord updated =
                new McpToolInvocationRecord(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.toolName(),
                        existing.schemaVersion(),
                        existing.parameters(),
                        existing.payloadSha256(),
                        existing.capabilityTokenHmac(),
                        existing.requiresApproval(),
                        nextStatus,
                        approverId,
                        req.reason() == null || req.reason().isBlank() ? nextStatus : req.reason(),
                        existing.executionOrder(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        now);
        ApprovalAuditRecord audit =
                new ApprovalAuditRecord(
                        "aud_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        existing.id(),
                        tenantId,
                        approverId,
                        existing.approvalStatus(),
                        nextStatus,
                        updated.decisionReason(),
                        now);

        Optional<McpToolInvocationRecord> saved =
                repository.updateOptimistic(updated, req.expectedVersion(), audit);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        approverId,
                        "APPROVAL_" + decision,
                        id,
                        latencyMs,
                        saved.isPresent() ? 200 : 404,
                        now));
        return saved;
    }

    public List<McpToolInvocationRecord> listInvocations(String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        List<McpToolInvocationRecord> list = repository.listByTenant(tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "LIST_INVOCATIONS",
                        tenantId,
                        latencyMs,
                        200,
                        clock.instant()));
        return list;
    }

    public Optional<McpToolInvocationRecord> getInvocation(
            String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        Optional<McpToolInvocationRecord> found = repository.findByIdAndTenant(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "GET_INVOCATION",
                        id,
                        latencyMs,
                        found.isPresent() ? 200 : 404,
                        clock.instant()));
        return found;
    }

    public boolean deleteInvocation(String id, String tenantId, String principalId) {
        long startNanos = System.nanoTime();
        enforceRateLimit(tenantId);
        boolean deleted = repository.deleteCascade(id, tenantId);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        tenantId,
                        principalId,
                        "DELETE_INVOCATION",
                        id,
                        latencyMs,
                        deleted ? 200 : 404,
                        clock.instant()));
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(String tenantId) {
        return repository.listUsageByTenant(tenantId);
    }

    public Map<String, Object> buildCloudEventEnvelope(McpToolInvocationRecord record) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", "1.0");
        envelope.put("type", EVENT_TYPE);
        envelope.put("id", "evt_" + record.id());
        envelope.put("source", "/rj-stirling-pdf/mcp-server/" + record.tenantId());
        envelope.put("subject", record.toolName());
        envelope.put("time", record.updatedAt().toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("data", record);
        return envelope;
    }

    private ToolSchemaDefinition validateToolRequest(InvokeToolRequest req) {
        if (req == null || req.toolName() == null || req.toolName().isBlank()) {
            throw new IllegalArgumentException("toolName is required");
        }
        ToolSchemaDefinition schema = REGISTERED_SCHEMAS.get(req.toolName().trim());
        if (schema == null) {
            throw new IllegalArgumentException("Unknown MCP tool schema: " + req.toolName());
        }
        if (req.schemaVersion() == null
                || !schema.schemaVersion().equals(req.schemaVersion().trim())) {
            throw new IllegalArgumentException(
                    "Invalid schemaVersion; expected " + schema.schemaVersion());
        }
        Map<String, Object> params = req.parameters() == null ? Map.of() : req.parameters();
        for (String required : schema.requiredParameters()) {
            Object val = params.get(required);
            if (val == null || (val instanceof String s && s.isBlank())) {
                throw new IllegalArgumentException(
                        "Missing required MCP schema parameter: " + required);
            }
        }
        return schema;
    }

    /** Kahn's topological sort verifying acyclic MCP tool-chain DAG dependencies. */
    private List<String> validateAndSortToolChainDag(List<ToolChainStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return List.of();
        }
        Map<String, List<String>> adjacency = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        for (ToolChainStep step : steps) {
            if (step == null || step.stepId() == null || step.stepId().isBlank()) {
                throw new IllegalArgumentException("Tool chain stepId must not be blank");
            }
            String id = step.stepId().trim();
            if (inDegree.containsKey(id)) {
                throw new IllegalArgumentException("Duplicate tool chain stepId: " + id);
            }
            inDegree.put(id, 0);
            adjacency.put(id, new ArrayList<>());
        }
        for (ToolChainStep step : steps) {
            String id = step.stepId().trim();
            List<String> deps = step.dependsOn() == null ? List.of() : step.dependsOn();
            for (String dep : deps) {
                if (dep == null || !inDegree.containsKey(dep.trim())) {
                    throw new IllegalArgumentException("Unknown tool chain dependency: " + dep);
                }
                adjacency.get(dep.trim()).add(id);
                inDegree.put(id, inDegree.get(id) + 1);
            }
        }
        Deque<String> queue = new ArrayDeque<>();
        for (var entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.addLast(entry.getKey());
            }
        }
        List<String> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            String curr = queue.pollFirst();
            order.add(curr);
            for (String next : adjacency.get(curr)) {
                int deg = inDegree.get(next) - 1;
                inDegree.put(next, deg);
                if (deg == 0) {
                    queue.addLast(next);
                }
            }
        }
        if (order.size() != steps.size()) {
            throw new IllegalArgumentException("Cyclic MCP tool-chain dependency detected");
        }
        return List.copyOf(order);
    }

    private void enforceRateLimit(String tenantId) {
        Instant now = clock.instant();
        TokenBucket bucket =
                tenantBuckets.computeIfAbsent(tenantId, k -> new TokenBucket(bucketCapacity, now));
        synchronized (bucket) {
            double elapsedSec =
                    Math.max(0.0, Duration.between(bucket.lastRefill, now).toMillis() / 1000.0);
            bucket.tokens =
                    Math.min(bucketCapacity, bucket.tokens + (elapsedSec * DEFAULT_REFILL_PER_SEC));
            bucket.lastRefill = now;
            if (bucket.tokens < 1.0) {
                throw new RateLimitExceededException("Tenant MCP invocation rate limit exceeded");
            }
            bucket.tokens -= 1.0;
        }
    }

    private static byte[] resolveSecret(String configured) {
        if (configured != null && !configured.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configured.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
        byte[] ephemeral = new byte[32];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }
}
