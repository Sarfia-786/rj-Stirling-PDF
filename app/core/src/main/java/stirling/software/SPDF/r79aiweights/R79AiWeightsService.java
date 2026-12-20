package stirling.software.SPDF.r79aiweights;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.CreateModelResearchRequest;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.CreateModelResearchResult;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.DomainException;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelResearchRecord;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.ModelUsageEvent;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.StatusTransitionRequest;
import stirling.software.SPDF.r79aiweights.R79AiWeightsModels.UpdateModelResearchRequest;

import tools.jackson.databind.ObjectMapper;

/**
 * Business logic service for R43-F79 Open-Weight AI Model Research.
 *
 * <p>Enforces tenant isolation, idempotent creation with SHA-256 payload hashing, HMAC-SHA256
 * evaluation attestations, lifecycle state transitions, optimistic locking, and usage auditing.
 */
@Service
public class R79AiWeightsService {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final Map<String, Set<String>> ALLOWED_TRANSITIONS =
            Map.of(
                    "BENCHMARKING", Set.of("APPROVED", "REJECTED", "ARCHIVED"),
                    "APPROVED", Set.of("ARCHIVED", "REJECTED"),
                    "REJECTED", Set.of("BENCHMARKING", "ARCHIVED"),
                    "ARCHIVED", Set.of());

    private final R79AiWeightsRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] evalHmacKey;

    @Autowired
    public R79AiWeightsService(
            R79AiWeightsRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r79.eval-hmac-secret:}") String configuredHmacSecret) {
        this(repository, objectMapper, resolveHmacKey(configuredHmacSecret));
    }

    public R79AiWeightsService(
            R79AiWeightsRepository repository, ObjectMapper objectMapper, byte[] evalHmacKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (evalHmacKey == null || evalHmacKey.length < 32) {
            throw new IllegalArgumentException("evalHmacKey must be at least 32 bytes");
        }
        this.evalHmacKey = evalHmacKey.clone();
    }

    public CreateModelResearchResult create(
            PlatformAuthPrincipal principal,
            String idempotencyKeyHeader,
            CreateModelResearchRequest req,
            String correlationId) {
        if (req == null) {
            throw new DomainException(400, "INVALID_REQUEST", "Request body is required");
        }
        String idempotencyKey = resolveIdempotencyKey(idempotencyKeyHeader, req.idempotencyKey());
        String modelName = validateModelName(req.modelName());
        String taskDomain =
                R79AiWeightsModels.normalizeEnum(
                        req.taskDomain(), "TASK_DOMAIN", R79AiWeightsModels.VALID_TASK_DOMAINS);
        String licenseTier =
                R79AiWeightsModels.normalizeEnum(
                        req.licenseTier(), "LICENSE_TIER", R79AiWeightsModels.VALID_LICENSE_TIERS);
        int parameterCountM = validateParameterCount(req.parameterCountM());
        boolean localQuantized = req.localQuantized() == null || req.localQuantized();
        String status =
                (req.status() == null || req.status().isBlank())
                        ? "BENCHMARKING"
                        : R79AiWeightsModels.normalizeEnum(
                                req.status(), "STATUS", R79AiWeightsModels.VALID_STATUSES);

        String payloadSha256 =
                computePayloadSha256(
                        principal.tenantId(),
                        modelName,
                        taskDomain,
                        licenseTier,
                        parameterCountM,
                        localQuantized,
                        status);

        Optional<ModelResearchRecord> existingOpt =
                repository.findByIdempotencyKey(principal.tenantId(), idempotencyKey);
        if (existingOpt.isPresent()) {
            ModelResearchRecord existing = existingOpt.get();
            if (!existing.payloadSha256().equals(payloadSha256)) {
                throw new DomainException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a different payload");
            }
            recordUsage(
                    principal,
                    existing.id(),
                    "CREATE_REPLAY",
                    idempotencyKey,
                    existing.parameterCountM(),
                    200,
                    "MODEL_RESEARCH_REPLAYED",
                    correlationId);
            return new CreateModelResearchResult(existing, true);
        }

        Instant now = Instant.now();
        String id = "mr_" + UUID.randomUUID().toString().replace("-", "");
        String evalHmac = computeEvalHmac(id, principal.tenantId(), payloadSha256, status);

        ModelResearchRecord created =
                new ModelResearchRecord(
                        id,
                        principal.tenantId(),
                        idempotencyKey,
                        modelName,
                        taskDomain,
                        licenseTier,
                        parameterCountM,
                        localQuantized,
                        evalHmac,
                        status,
                        payloadSha256,
                        1,
                        principal.principalId(),
                        now,
                        now);
        repository.insert(created);
        recordUsage(
                principal,
                created.id(),
                "CREATE",
                idempotencyKey,
                created.parameterCountM(),
                201,
                "MODEL_RESEARCH_CREATED",
                correlationId);
        return new CreateModelResearchResult(created, false);
    }

    public ModelResearchRecord getById(
            PlatformAuthPrincipal principal, String id, String correlationId) {
        ModelResearchRecord record =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new DomainException(
                                                404,
                                                "NOT_FOUND",
                                                "Model research record not found"));
        recordUsage(
                principal,
                record.id(),
                "READ",
                record.idempotencyKey(),
                record.parameterCountM(),
                200,
                "MODEL_RESEARCH_READ",
                correlationId);
        return record;
    }

    public List<ModelResearchRecord> list(
            PlatformAuthPrincipal principal,
            String statusFilter,
            String taskDomainFilter,
            Integer limit,
            Integer offset) {
        String normalizedStatus =
                (statusFilter == null || statusFilter.isBlank())
                        ? null
                        : R79AiWeightsModels.normalizeEnum(
                                statusFilter, "STATUS", R79AiWeightsModels.VALID_STATUSES);
        String normalizedDomain =
                (taskDomainFilter == null || taskDomainFilter.isBlank())
                        ? null
                        : R79AiWeightsModels.normalizeEnum(
                                taskDomainFilter,
                                "TASK_DOMAIN",
                                R79AiWeightsModels.VALID_TASK_DOMAINS);
        int safeLimit = (limit == null || limit <= 0) ? 50 : Math.min(limit, 200);
        int safeOffset = (offset == null || offset < 0) ? 0 : offset;
        return repository.listByTenant(
                principal.tenantId(), normalizedStatus, normalizedDomain, safeLimit, safeOffset);
    }

    public ModelResearchRecord update(
            PlatformAuthPrincipal principal,
            String id,
            UpdateModelResearchRequest req,
            String correlationId) {
        if (req == null) {
            throw new DomainException(400, "INVALID_REQUEST", "Request body is required");
        }
        ModelResearchRecord current =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new DomainException(
                                                404,
                                                "NOT_FOUND",
                                                "Model research record not found"));

        int expectedVersion =
                req.expectedVersion() == null ? current.version() : req.expectedVersion();
        if (expectedVersion != current.version()) {
            throw new DomainException(
                    409,
                    "VERSION_CONFLICT",
                    "Expected version " + expectedVersion + " does not match " + current.version());
        }

        String modelName =
                (req.modelName() == null || req.modelName().isBlank())
                        ? current.modelName()
                        : validateModelName(req.modelName());
        String taskDomain =
                (req.taskDomain() == null || req.taskDomain().isBlank())
                        ? current.taskDomain()
                        : R79AiWeightsModels.normalizeEnum(
                                req.taskDomain(),
                                "TASK_DOMAIN",
                                R79AiWeightsModels.VALID_TASK_DOMAINS);
        String licenseTier =
                (req.licenseTier() == null || req.licenseTier().isBlank())
                        ? current.licenseTier()
                        : R79AiWeightsModels.normalizeEnum(
                                req.licenseTier(),
                                "LICENSE_TIER",
                                R79AiWeightsModels.VALID_LICENSE_TIERS);
        int parameterCountM =
                req.parameterCountM() == null
                        ? current.parameterCountM()
                        : validateParameterCount(req.parameterCountM());
        boolean localQuantized =
                req.localQuantized() == null ? current.localQuantized() : req.localQuantized();
        String targetStatus =
                (req.status() == null || req.status().isBlank())
                        ? current.status()
                        : R79AiWeightsModels.normalizeEnum(
                                req.status(), "STATUS", R79AiWeightsModels.VALID_STATUSES);

        if (!targetStatus.equals(current.status())) {
            validateTransition(current.status(), targetStatus);
        }

        String payloadSha256 =
                computePayloadSha256(
                        principal.tenantId(),
                        modelName,
                        taskDomain,
                        licenseTier,
                        parameterCountM,
                        localQuantized,
                        targetStatus);
        String evalHmac =
                computeEvalHmac(current.id(), principal.tenantId(), payloadSha256, targetStatus);
        Instant now = Instant.now();

        ModelResearchRecord updated =
                new ModelResearchRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        modelName,
                        taskDomain,
                        licenseTier,
                        parameterCountM,
                        localQuantized,
                        evalHmac,
                        targetStatus,
                        payloadSha256,
                        current.version() + 1,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        if (!repository.updateWithVersion(updated, expectedVersion)) {
            throw new DomainException(
                    409,
                    "VERSION_CONFLICT",
                    "Concurrent modification detected for model research record " + id);
        }
        recordUsage(
                principal,
                updated.id(),
                "UPDATE",
                updated.idempotencyKey(),
                updated.parameterCountM(),
                200,
                "MODEL_RESEARCH_UPDATED",
                correlationId);
        return updated;
    }

    public ModelResearchRecord transitionStatus(
            PlatformAuthPrincipal principal,
            String id,
            StatusTransitionRequest req,
            String correlationId) {
        if (req == null || req.status() == null || req.status().isBlank()) {
            throw new DomainException(400, "INVALID_STATUS", "Target status is required");
        }
        return update(
                principal,
                id,
                new UpdateModelResearchRequest(
                        null, null, null, null, null, req.status(), req.expectedVersion()),
                correlationId);
    }

    public void delete(PlatformAuthPrincipal principal, String id, String correlationId) {
        if (!repository.delete(principal.tenantId(), id)) {
            throw new DomainException(404, "NOT_FOUND", "Model research record not found");
        }
        // Usage rows are removed via ON DELETE CASCADE foreign key.
    }

    public List<ModelUsageEvent> listUsage(
            PlatformAuthPrincipal principal, String modelId, Integer limit) {
        repository
                .findById(principal.tenantId(), modelId)
                .orElseThrow(
                        () ->
                                new DomainException(
                                        404, "NOT_FOUND", "Model research record not found"));
        int safeLimit = (limit == null || limit <= 0) ? 50 : Math.min(limit, 200);
        return repository.listUsageEvents(principal.tenantId(), modelId, safeLimit);
    }

    public String computeEvalHmac(String id, String tenantId, String payloadSha256, String status) {
        String signingInput = id + "|" + tenantId + "|" + payloadSha256 + "|" + status;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(evalHmacKey, HMAC_ALG));
            return toHex(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private String computePayloadSha256(
            String tenantId,
            String modelName,
            String taskDomain,
            String licenseTier,
            int parameterCountM,
            boolean localQuantized,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("tenantId", tenantId);
        canonical.put("modelName", modelName);
        canonical.put("taskDomain", taskDomain);
        canonical.put("licenseTier", licenseTier);
        canonical.put("parameterCountM", parameterCountM);
        canonical.put("localQuantized", localQuantized);
        canonical.put("status", status);
        String json = objectMapper.writeValueAsString(canonical);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String modelId,
            String operation,
            String idempotencyKey,
            int parameterCountM,
            int httpStatus,
            String eventType,
            String correlationId) {
        ModelUsageEvent event =
                new ModelUsageEvent(
                        "mu_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        modelId,
                        operation,
                        principal.principalId(),
                        idempotencyKey,
                        parameterCountM,
                        httpStatus,
                        eventType,
                        correlationId == null || correlationId.isBlank()
                                ? UUID.randomUUID().toString()
                                : correlationId,
                        Instant.now());
        repository.insertUsageEvent(event);
    }

    private static void validateTransition(String fromStatus, String toStatus) {
        Set<String> allowed = ALLOWED_TRANSITIONS.getOrDefault(fromStatus, Set.of());
        if (!allowed.contains(toStatus)) {
            throw new DomainException(
                    409,
                    "INVALID_TRANSITION",
                    "Transition from " + fromStatus + " to " + toStatus + " is not permitted");
        }
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String candidate = (headerKey != null && !headerKey.isBlank()) ? headerKey.trim() : bodyKey;
        if (candidate == null || candidate.isBlank()) {
            throw new DomainException(
                    400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header or field is required");
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 128) {
            throw new DomainException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency key must not exceed 128 chars");
        }
        return trimmed;
    }

    private static String validateModelName(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            throw new DomainException(400, "INVALID_MODEL_NAME", "modelName is required");
        }
        String trimmed = modelName.trim();
        if (trimmed.length() > 200) {
            throw new DomainException(
                    400, "INVALID_MODEL_NAME", "modelName must not exceed 200 characters");
        }
        return trimmed;
    }

    private static int validateParameterCount(Integer parameterCountM) {
        if (parameterCountM == null
                || parameterCountM < R79AiWeightsModels.MIN_PARAMETER_COUNT_M
                || parameterCountM > R79AiWeightsModels.MAX_PARAMETER_COUNT_M) {
            throw new DomainException(
                    400,
                    "INVALID_PARAMETER_COUNT",
                    "parameterCountM must be between "
                            + R79AiWeightsModels.MIN_PARAMETER_COUNT_M
                            + " and "
                            + R79AiWeightsModels.MAX_PARAMETER_COUNT_M);
        }
        return parameterCountM;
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
}
