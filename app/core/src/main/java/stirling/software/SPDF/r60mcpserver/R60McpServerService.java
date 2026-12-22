package stirling.software.SPDF.r60mcpserver;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r60mcpserver.R60McpServerModels.CloudEventEnvelope;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.CreateMcpToolRequest;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.McpToolRecord;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.R60McpServerException;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.ServiceResult;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.ToolStatus;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.TransportMode;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.UpdateMcpToolRequest;
import stirling.software.SPDF.r60mcpserver.R60McpServerModels.UsageLedgerRecord;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F60 (MCP Server for Agentic PDF Ops). Enforces validation, idempotency
 * replay/conflict checks, SHA-256 payload hashing, HMAC-SHA256 manifest sealing, optimistic
 * locking, per-tenant token-bucket rate limiting, circuit breaking, and SSE CloudEvents.
 */
@Service
public class R60McpServerService {

    private static final String EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/mcp-server-for-agentic-pdf-ops";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final long CIRCUIT_OPEN_DURATION_MS = 30_000L;

    private final R60McpServerRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] hmacSecret;
    private final double maxTokens;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitState> circuitBreakers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> sseSubscribers =
            new ConcurrentHashMap<>();

    @Autowired
    public R60McpServerService(
            R60McpServerRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r60.mcp.hmac-secret:stirling-r60-mcp-default-hmac-key-32b}")
                    String hmacSecretValue,
            @Value("${stirling.r60.mcp.rate-limit.capacity:60.0}") double maxTokens,
            @Value("${stirling.r60.mcp.rate-limit.refill-per-sec:10.0}")
                    double refillTokensPerSecond) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                hmacSecretValue.getBytes(StandardCharsets.UTF_8),
                maxTokens,
                refillTokensPerSecond);
    }

    public R60McpServerService(
            R60McpServerRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            byte[] hmacSecret,
            double maxTokens,
            double refillTokensPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (hmacSecret == null || hmacSecret.length < 16) {
            throw new IllegalArgumentException("hmacSecret must be at least 16 bytes");
        }
        this.hmacSecret = hmacSecret.clone();
        this.maxTokens = Math.max(1.0, maxTokens);
        this.refillTokensPerSecond = Math.max(0.0001, refillTokensPerSecond);
    }

    public ServiceResult<McpToolRecord> createTool(
            String tenantId,
            String actorId,
            String headerIdempotencyKey,
            CreateMcpToolRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R60McpServerException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String toolName = validateToolName(request.toolName());
        TransportMode transportMode = parseTransportMode(request.transportMode());
        int maxPagesPerCall = validateMaxPagesPerCall(request.maxPagesPerCall());
        boolean requireHumanApproval = Boolean.TRUE.equals(request.requireHumanApproval());

        String canonicalPayload =
                canonicalCreatePayload(
                        toolName, transportMode, maxPagesPerCall, requireHumanApproval);
        String payloadSha256 = sha256Hex(canonicalPayload);

        Optional<McpToolRecord> existing =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> repository.findToolByIdempotencyKey(tenantId, idempotencyKey));
        if (existing.isPresent()) {
            McpToolRecord prev = existing.get();
            if (!prev.payloadSha256().equals(payloadSha256)) {
                throw new R60McpServerException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency-Key already used with a different payload",
                        false);
            }
            return new ServiceResult<>(200, prev, true);
        }

        Instant now = Instant.now(clock);
        String id = "mcp_" + UUID.randomUUID().toString().replace("-", "");
        ToolStatus initialStatus = ToolStatus.ENABLED;
        String manifestHmac =
                computeManifestHmac(
                        tenantId,
                        id,
                        toolName,
                        transportMode,
                        maxPagesPerCall,
                        requireHumanApproval,
                        initialStatus,
                        1);

        McpToolRecord record =
                new McpToolRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        toolName,
                        transportMode,
                        maxPagesPerCall,
                        requireHumanApproval,
                        manifestHmac,
                        initialStatus,
                        payloadSha256,
                        1,
                        actorId,
                        now,
                        now);

        McpToolRecord saved =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            McpToolRecord inserted = repository.insertTool(record);
                            repository.insertUsage(
                                    new UsageLedgerRecord(
                                            "use_" + UUID.randomUUID().toString().replace("-", ""),
                                            tenantId,
                                            inserted.id(),
                                            "CREATE",
                                            actorId,
                                            idempotencyKey,
                                            inserted.maxPagesPerCall(),
                                            201,
                                            "stirling.r60.mcp.tool.created.v1",
                                            correlationId,
                                            now));
                            return inserted;
                        });

        publishEvent(
                tenantId,
                "stirling.r60.mcp.tool.created.v1",
                correlationId,
                Map.of(
                        "mcpToolId", saved.id(),
                        "toolName", saved.toolName(),
                        "transportMode", saved.transportMode().name(),
                        "maxPagesPerCall", saved.maxPagesPerCall(),
                        "status", saved.status().name(),
                        "version", saved.version()));
        return new ServiceResult<>(201, saved, false);
    }

    public List<McpToolRecord> listTools(String tenantId, int limit, int offset) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listTools(tenantId, limit, offset));
    }

    public McpToolRecord getTool(String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R60McpServerException(400, "INVALID_ID", "MCP tool ID is required", false);
        }
        return executeWithCircuitBreaker(
                tenantId,
                () ->
                        repository
                                .findToolById(tenantId, id.trim())
                                .orElseThrow(
                                        () ->
                                                new R60McpServerException(
                                                        404,
                                                        "MCP_TOOL_NOT_FOUND",
                                                        "MCP tool not found: " + id,
                                                        false)));
    }

    public McpToolRecord updateTool(
            String tenantId,
            String actorId,
            String id,
            UpdateMcpToolRequest request,
            String correlationId) {
        enforceGuardrails(tenantId);
        if (request == null) {
            throw new R60McpServerException(
                    400, "INVALID_REQUEST", "Request body must not be null", false);
        }
        if (request.version() == null || request.version() < 1) {
            throw new R60McpServerException(
                    400, "INVALID_VERSION", "Expected version >= 1 is required", false);
        }

        McpToolRecord current = getTool(tenantId, actorId, id, correlationId);
        if (current.version() != request.version()) {
            throw new R60McpServerException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "MCP tool version mismatch: expected "
                            + request.version()
                            + " but current is "
                            + current.version(),
                    false);
        }

        String nextToolName =
                request.toolName() == null
                        ? current.toolName()
                        : validateToolName(request.toolName());
        TransportMode nextTransportMode =
                request.transportMode() == null
                        ? current.transportMode()
                        : parseTransportMode(request.transportMode());
        int nextMaxPages =
                request.maxPagesPerCall() == null
                        ? current.maxPagesPerCall()
                        : validateMaxPagesPerCall(request.maxPagesPerCall());
        boolean nextRequireApproval =
                request.requireHumanApproval() == null
                        ? current.requireHumanApproval()
                        : request.requireHumanApproval();
        ToolStatus nextStatus =
                request.status() == null ? current.status() : parseStatus(request.status());

        int nextVersion = current.version() + 1;
        Instant now = Instant.now(clock);
        String nextPayloadSha =
                sha256Hex(
                        canonicalCreatePayload(
                                nextToolName,
                                nextTransportMode,
                                nextMaxPages,
                                nextRequireApproval));
        String nextHmac =
                computeManifestHmac(
                        tenantId,
                        current.id(),
                        nextToolName,
                        nextTransportMode,
                        nextMaxPages,
                        nextRequireApproval,
                        nextStatus,
                        nextVersion);

        McpToolRecord updated =
                new McpToolRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        nextToolName,
                        nextTransportMode,
                        nextMaxPages,
                        nextRequireApproval,
                        nextHmac,
                        nextStatus,
                        nextPayloadSha,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        boolean ok =
                executeWithCircuitBreaker(
                        tenantId,
                        () -> {
                            boolean applied =
                                    repository.updateToolOptimistic(updated, request.version());
                            if (applied) {
                                repository.insertUsage(
                                        new UsageLedgerRecord(
                                                "use_"
                                                        + UUID.randomUUID()
                                                                .toString()
                                                                .replace("-", ""),
                                                tenantId,
                                                updated.id(),
                                                "UPDATE",
                                                actorId,
                                                updated.idempotencyKey(),
                                                updated.maxPagesPerCall(),
                                                200,
                                                "stirling.r60.mcp.tool.updated.v1",
                                                correlationId,
                                                now));
                            }
                            return applied;
                        });
        if (!ok) {
            throw new R60McpServerException(
                    409,
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "MCP tool was modified concurrently; retry with latest version",
                    false);
        }

        publishEvent(
                tenantId,
                "stirling.r60.mcp.tool.updated.v1",
                correlationId,
                Map.of(
                        "mcpToolId", updated.id(),
                        "toolName", updated.toolName(),
                        "transportMode", updated.transportMode().name(),
                        "maxPagesPerCall", updated.maxPagesPerCall(),
                        "status", updated.status().name(),
                        "version", updated.version()));
        return updated;
    }

    public void deleteTool(String tenantId, String actorId, String id, String correlationId) {
        enforceGuardrails(tenantId);
        if (id == null || id.isBlank()) {
            throw new R60McpServerException(400, "INVALID_ID", "MCP tool ID is required", false);
        }
        boolean deleted =
                executeWithCircuitBreaker(
                        tenantId, () -> repository.deleteTool(tenantId, id.trim()));
        if (!deleted) {
            throw new R60McpServerException(
                    404, "MCP_TOOL_NOT_FOUND", "MCP tool not found: " + id, false);
        }
        publishEvent(
                tenantId,
                "stirling.r60.mcp.tool.deleted.v1",
                correlationId,
                Map.of("mcpToolId", id.trim(), "deletedBy", actorId));
    }

    public List<UsageLedgerRecord> listUsage(String tenantId, String mcpToolId, int limit) {
        enforceGuardrails(tenantId);
        return executeWithCircuitBreaker(
                tenantId, () -> repository.listUsage(tenantId, mcpToolId, limit));
    }

    public SseEmitter subscribeEvents(String tenantId) {
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> list =
                sseSubscribers.computeIfAbsent(tenantId, ignored -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());
        return emitter;
    }

    public void recordBackendFailure(String tenantId) {
        CircuitState state =
                circuitBreakers.computeIfAbsent(tenantId, ignored -> new CircuitState());
        int failures = state.consecutiveFailures.incrementAndGet();
        if (failures >= CIRCUIT_FAILURE_THRESHOLD) {
            state.openUntilEpochMs.set(clock.millis() + CIRCUIT_OPEN_DURATION_MS);
        }
    }

    private void recordBackendSuccess(String tenantId) {
        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null) {
            state.consecutiveFailures.set(0);
            state.openUntilEpochMs.set(0L);
        }
    }

    private void enforceGuardrails(String tenantId) {
        TokenBucket bucket =
                rateLimiters.computeIfAbsent(
                        tenantId,
                        ignored ->
                                new TokenBucket(maxTokens, refillTokensPerSecond, clock.millis()));
        if (!bucket.tryConsume(clock.millis())) {
            throw new R60McpServerException(
                    429,
                    "RATE_LIMITED",
                    "Too many MCP server requests for tenant; retry later",
                    true);
        }

        CircuitState state = circuitBreakers.get(tenantId);
        if (state != null && clock.millis() < state.openUntilEpochMs.get()) {
            throw new R60McpServerException(
                    503,
                    "CIRCUIT_OPEN",
                    "MCP server backend circuit breaker is open; retry later",
                    true);
        }
    }

    private <T> T executeWithCircuitBreaker(String tenantId, CheckedSupplier<T> supplier) {
        try {
            T result = supplier.get();
            recordBackendSuccess(tenantId);
            return result;
        } catch (R60McpServerException ex) {
            if (ex.getHttpStatus() >= 500) {
                recordBackendFailure(tenantId);
            }
            throw ex;
        }
    }

    private void publishEvent(
            String tenantId, String eventType, String correlationId, Map<String, Object> data) {
        CopyOnWriteArrayList<SseEmitter> list = sseSubscribers.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        CloudEventEnvelope envelope =
                new CloudEventEnvelope(
                        "1.0",
                        "evt_" + UUID.randomUUID().toString().replace("-", ""),
                        EVENT_SOURCE,
                        eventType,
                        Instant.now(clock).toString(),
                        "application/json",
                        tenantId,
                        correlationId,
                        new LinkedHashMap<>(data));
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventType).data(json));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    private String computeManifestHmac(
            String tenantId,
            String id,
            String toolName,
            TransportMode transportMode,
            int maxPagesPerCall,
            boolean requireHumanApproval,
            ToolStatus status,
            int version) {
        String message =
                String.join(
                        "|",
                        tenantId,
                        id,
                        toolName,
                        transportMode.name(),
                        Integer.toString(maxPagesPerCall),
                        Boolean.toString(requireHumanApproval),
                        status.name(),
                        Integer.toString(version));
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacSecret, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", ex);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String canonicalCreatePayload(
            String toolName,
            TransportMode transportMode,
            int maxPagesPerCall,
            boolean requireHumanApproval) {
        return String.join(
                "|",
                toolName,
                transportMode.name(),
                Integer.toString(maxPagesPerCall),
                Boolean.toString(requireHumanApproval));
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw new R60McpServerException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required", false);
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw new R60McpServerException(
                    400,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters",
                    false);
        }
        return trimmed;
    }

    private static String validateToolName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            throw new R60McpServerException(
                    400, "INVALID_TOOL_NAME", "toolName is required", false);
        }
        String trimmed = toolName.trim();
        if (trimmed.length() > 255) {
            throw new R60McpServerException(
                    400, "INVALID_TOOL_NAME", "toolName must be at most 255 characters", false);
        }
        return trimmed;
    }

    private static int validateMaxPagesPerCall(Integer maxPagesPerCall) {
        if (maxPagesPerCall == null || maxPagesPerCall < 1 || maxPagesPerCall > 5000) {
            throw new R60McpServerException(
                    400,
                    "INVALID_MAX_PAGES_PER_CALL",
                    "maxPagesPerCall must be between 1 and 5000 inclusive",
                    false);
        }
        return maxPagesPerCall;
    }

    private static TransportMode parseTransportMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R60McpServerException(
                    400, "INVALID_TRANSPORT_MODE", "transportMode is required", false);
        }
        try {
            return TransportMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R60McpServerException(
                    400, "INVALID_TRANSPORT_MODE", "Unsupported transportMode: " + raw, false);
        }
    }

    private static ToolStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new R60McpServerException(400, "INVALID_STATUS", "status is required", false);
        }
        try {
            return ToolStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new R60McpServerException(
                    400, "INVALID_STATUS", "Unsupported status: " + raw, false);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get();
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerMs;
        private double tokens;
        private long lastRefillMs;

        TokenBucket(double capacity, double refillPerSecond, long nowMs) {
            this.capacity = capacity;
            this.refillPerMs = refillPerSecond / 1000.0;
            this.tokens = capacity;
            this.lastRefillMs = nowMs;
        }

        synchronized boolean tryConsume(long nowMs) {
            long elapsed = Math.max(0L, nowMs - lastRefillMs);
            if (elapsed > 0L) {
                tokens = Math.min(capacity, tokens + elapsed * refillPerMs);
                lastRefillMs = nowMs;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private static final class CircuitState {
        final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        final AtomicLong openUntilEpochMs = new AtomicLong(0L);
    }
}
