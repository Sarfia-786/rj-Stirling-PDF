package stirling.software.SPDF.r19onboarding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.AdvanceStageRequest;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.CreateOnboardingRequest;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingEventRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.OnboardingProgressRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.TemplateStepNode;
import stirling.software.SPDF.r19onboarding.R19OnboardingModels.UsageLedgerRecord;
import stirling.software.SPDF.r19onboarding.R19OnboardingRepository.CreateResult;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core domain service for R43-F19 (Zero-Friction Importer & Interactive Templates).
 *
 * <p>Provides:
 *
 * <ul>
 *   <li>Strict progressive disclosure state machine ({@code DISCOVERY -> TEMPLATE_SELECTED ->
 *       IMPORT_VALIDATED -> COMPLETED}).
 *   <li>Kahn's deterministic topological DAG validation for interactive template steps and SHA-256
 *       template manifest checksumming.
 *   <li>Per-tenant adaptive token-bucket rate limiting, server-measured latency, CloudEvents 1.0
 *       envelopes, SSE broadcasting, and immutable usage ledger recording.
 * </ul>
 */
@Service
public class R19OnboardingService {

    public static final String STAGE_DISCOVERY = "DISCOVERY";
    public static final String STAGE_TEMPLATE_SELECTED = "TEMPLATE_SELECTED";
    public static final String STAGE_IMPORT_VALIDATED = "IMPORT_VALIDATED";
    public static final String STAGE_COMPLETED = "COMPLETED";

    public static final String CLOUDEVENT_SPEC_VERSION = "1.0";
    public static final String CLOUDEVENT_TYPE =
            "com.signet.r43.zero_friction_importer_interactive_templates.v1";
    public static final String CLOUDEVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/zero-friction-importer-interactive-templates";

    private static final Set<String> VALID_STAGES =
            Set.of(
                    STAGE_DISCOVERY,
                    STAGE_TEMPLATE_SELECTED,
                    STAGE_IMPORT_VALIDATED,
                    STAGE_COMPLETED);

    private static final Map<String, String> ALLOWED_NEXT_STAGE =
            Map.of(
                    STAGE_DISCOVERY, STAGE_TEMPLATE_SELECTED,
                    STAGE_TEMPLATE_SELECTED, STAGE_IMPORT_VALIDATED,
                    STAGE_IMPORT_VALIDATED, STAGE_COMPLETED);

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9._:/-]{1,128}$");
    private static final double DEFAULT_BUCKET_CAPACITY = 60.0;
    private static final double DEFAULT_REFILL_PER_SECOND = 30.0;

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

    public record CreateOutcome(
            OnboardingProgressRecord record,
            boolean replayed,
            long latencyMs,
            OnboardingEventRecord event) {}

    public record StageOutcome(
            OnboardingProgressRecord record, long latencyMs, OnboardingEventRecord event) {}

    public record ValidatedTemplateDag(List<String> topologicalOrder, String templateSha256) {}

    private static final class AdaptiveTokenBucket {
        private final double maxCapacity;
        private final double baseRefillPerSecond;
        private double tokens;
        private long lastRefillNanos;
        private int consecutiveRejections;

        private AdaptiveTokenBucket(double capacity, double refillPerSecond, long nowNanos) {
            this.maxCapacity = capacity;
            this.baseRefillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillNanos = nowNanos;
            this.consecutiveRejections = 0;
        }

        synchronized long tryConsume(long nowNanos) {
            double elapsedSeconds = Math.max(0.0, (nowNanos - lastRefillNanos) / 1_000_000_000.0);
            double adaptiveFactor = Math.max(0.25, 1.0 - (consecutiveRejections * 0.1));
            double effectiveRefill = baseRefillPerSecond * adaptiveFactor;
            if (elapsedSeconds > 0.0) {
                tokens = Math.min(maxCapacity, tokens + (elapsedSeconds * effectiveRefill));
                lastRefillNanos = nowNanos;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                consecutiveRejections = Math.max(0, consecutiveRejections - 1);
                return 0L;
            }
            consecutiveRejections = Math.min(10, consecutiveRejections + 1);
            double needed = 1.0 - tokens;
            double waitSeconds = effectiveRefill <= 0.0 ? 1.0 : needed / effectiveRefill;
            return Math.max(1L, (long) Math.ceil(waitSeconds));
        }
    }

    private final R19OnboardingRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final double bucketCapacity;
    private final double bucketRefillPerSecond;

    private final ConcurrentHashMap<String, AdaptiveTokenBucket> rateBucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R19OnboardingService(R19OnboardingRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_BUCKET_CAPACITY,
                DEFAULT_REFILL_PER_SECOND);
    }

    public R19OnboardingService(
            R19OnboardingRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            double bucketCapacity,
            double bucketRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.bucketCapacity = Math.max(1.0, bucketCapacity);
        this.bucketRefillPerSecond = Math.max(0.0, bucketRefillPerSecond);
    }

    public CreateOutcome createOnboarding(
            PlatformAuthPrincipal principal,
            String idempotencyKey,
            CreateOnboardingRequest request) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());

        if (idempotencyKey == null
                || idempotencyKey.isBlank()
                || idempotencyKey.trim().length() > 255) {
            throw new IllegalArgumentException(
                    "Idempotency-Key header is required and must be 1..255 characters");
        }
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        String templateKey = validateIdentifier("templateKey", request.templateKey());
        String sourceFormat =
                validateIdentifier("sourceFormat", request.sourceFormat()).toUpperCase(Locale.ROOT);
        int importedItemCount =
                request.importedItemCount() == null ? 0 : request.importedItemCount();
        if (importedItemCount < 0) {
            throw new IllegalArgumentException("importedItemCount must be >= 0");
        }

        ValidatedTemplateDag validatedDag = validateAndOrderTemplateDag(request.steps());
        String payloadSha256 =
                computePayloadSha256(
                        templateKey,
                        sourceFormat,
                        importedItemCount,
                        request.steps(),
                        request.metadata());

        Instant now = clock.instant();
        String onboardingId = "onb_" + UUID.randomUUID();
        String normalizedIdemKey = idempotencyKey.trim();

        OnboardingProgressRecord candidate =
                new OnboardingProgressRecord(
                        onboardingId,
                        principal.tenantId(),
                        normalizedIdemKey,
                        templateKey,
                        sourceFormat,
                        STAGE_DISCOVERY,
                        validatedDag.topologicalOrder(),
                        validatedDag.templateSha256(),
                        importedItemCount,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        OnboardingEventRecord initialEvent =
                buildCloudEvent(
                        onboardingId,
                        principal,
                        templateKey,
                        null,
                        STAGE_DISCOVERY,
                        1L,
                        validatedDag.templateSha256(),
                        now,
                        "Session initialized");

        CreateResult result = repository.createIdempotent(candidate, initialEvent);
        long latencyMs = elapsedMillis(startNanos);

        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID(),
                        principal.tenantId(),
                        result.record().id(),
                        result.replayed() ? "CREATE_REPLAY" : "CREATE",
                        principal.principalId(),
                        result.record().importedItemCount(),
                        latencyMs,
                        result.replayed() ? 200 : 201,
                        principal.correlationId(),
                        clock.instant()));

        if (!result.replayed()) {
            broadcastCloudEvent(principal.tenantId(), initialEvent);
        }

        return new CreateOutcome(
                result.record(),
                result.replayed(),
                latencyMs,
                result.replayed() ? null : initialEvent);
    }

    public List<OnboardingProgressRecord> listOnboarding(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        return repository.findAllByTenant(principal.tenantId());
    }

    public Optional<OnboardingProgressRecord> getOnboarding(
            PlatformAuthPrincipal principal, String id) {
        enforceRateLimit(principal.tenantId());
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Onboarding id must not be blank");
        }
        return repository.findById(principal.tenantId(), id.trim());
    }

    public List<OnboardingEventRecord> getOnboardingEvents(
            PlatformAuthPrincipal principal, String id) {
        if (id == null || id.isBlank()) {
            return List.of();
        }
        return repository.findEventsByOnboardingId(principal.tenantId(), id.trim());
    }

    public Optional<StageOutcome> advanceStage(
            PlatformAuthPrincipal principal, String id, AdvanceStageRequest request) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());

        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Onboarding id must not be blank");
        }
        if (request == null) {
            throw new IllegalArgumentException("Stage advance request must not be null");
        }
        if (request.targetStage() == null || request.targetStage().isBlank()) {
            throw new IllegalArgumentException("targetStage must not be blank");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new IllegalArgumentException("expectedVersion must be >= 1");
        }

        String normalizedTarget = request.targetStage().trim().toUpperCase(Locale.ROOT);
        if (!VALID_STAGES.contains(normalizedTarget)) {
            throw new IllegalArgumentException("Unsupported onboarding stage: " + normalizedTarget);
        }

        Optional<OnboardingProgressRecord> existingOpt =
                repository.findById(principal.tenantId(), id.trim());
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        OnboardingProgressRecord existing = existingOpt.get();

        // Check optimistic version before state transition so stale writers always get
        // VERSION_CONFLICT.
        if (existing.version() != request.expectedVersion()) {
            throw new R19OnboardingRepository.VersionConflictException(
                    "VERSION_CONFLICT: expected version "
                            + request.expectedVersion()
                            + " but current version is "
                            + existing.version());
        }

        String expectedNext = ALLOWED_NEXT_STAGE.get(existing.currentStage());
        if (expectedNext == null || !expectedNext.equals(normalizedTarget)) {
            throw new IllegalStateException(
                    "INVALID_STAGE_TRANSITION: cannot transition from "
                            + existing.currentStage()
                            + " to "
                            + normalizedTarget);
        }

        int nextImportedCount =
                request.importedItemCount() == null
                        ? existing.importedItemCount()
                        : request.importedItemCount();
        if (nextImportedCount < 0) {
            throw new IllegalArgumentException("importedItemCount must be >= 0");
        }

        Instant now = clock.instant();
        OnboardingEventRecord stageEvent =
                buildCloudEvent(
                        existing.id(),
                        principal,
                        existing.templateKey(),
                        existing.currentStage(),
                        normalizedTarget,
                        existing.version() + 1L,
                        existing.templateSha256(),
                        now,
                        request.note());

        Optional<OnboardingProgressRecord> updatedOpt =
                repository.advanceStageOptimistic(
                        principal.tenantId(),
                        existing.id(),
                        request.expectedVersion(),
                        normalizedTarget,
                        nextImportedCount,
                        now,
                        stageEvent);

        if (updatedOpt.isEmpty()) {
            return Optional.empty();
        }

        OnboardingProgressRecord updated = updatedOpt.get();
        long latencyMs = elapsedMillis(startNanos);

        repository.appendUsage(
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID(),
                        principal.tenantId(),
                        updated.id(),
                        "ADVANCE_STAGE:" + normalizedTarget,
                        principal.principalId(),
                        updated.importedItemCount(),
                        latencyMs,
                        200,
                        principal.correlationId(),
                        clock.instant()));

        broadcastCloudEvent(principal.tenantId(), stageEvent);
        return Optional.of(new StageOutcome(updated, latencyMs, stageEvent));
    }

    public boolean deleteOnboarding(PlatformAuthPrincipal principal, String id) {
        long startNanos = System.nanoTime();
        enforceRateLimit(principal.tenantId());

        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Onboarding id must not be blank");
        }
        String trimmedId = id.trim();
        boolean deleted = repository.deleteById(principal.tenantId(), trimmedId);
        if (deleted) {
            long latencyMs = elapsedMillis(startNanos);
            repository.appendUsage(
                    new UsageLedgerRecord(
                            "usg_" + UUID.randomUUID(),
                            principal.tenantId(),
                            trimmedId,
                            "DELETE",
                            principal.principalId(),
                            0,
                            latencyMs,
                            200,
                            principal.correlationId(),
                            clock.instant()));
        }
        return deleted;
    }

    public List<UsageLedgerRecord> listUsage(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        return repository.findUsageByTenant(principal.tenantId());
    }

    public SseEmitter subscribeStream(PlatformAuthPrincipal principal) {
        enforceRateLimit(principal.tenantId());
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> tenantEmitters =
                emittersByTenant.computeIfAbsent(
                        principal.tenantId(), ignored -> new CopyOnWriteArrayList<>());
        tenantEmitters.add(emitter);

        Runnable cleanup = () -> tenantEmitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ignored -> cleanup.run());

        try {
            Map<String, Object> handshake = new LinkedHashMap<>();
            handshake.put("status", "connected");
            handshake.put("tenantId", principal.tenantId());
            handshake.put("eventType", CLOUDEVENT_TYPE);
            handshake.put("timestamp", clock.instant().toString());
            emitter.send(
                    SseEmitter.event()
                            .id(UUID.randomUUID().toString())
                            .name("connected")
                            .data(objectMapper.writeValueAsString(handshake)));
        } catch (IOException | JacksonException ex) {
            cleanup.run();
        }
        return emitter;
    }

    /**
     * Performs deterministic Kahn's topological sort over interactive template steps and computes a
     * canonical SHA-256 manifest checksum.
     */
    public ValidatedTemplateDag validateAndOrderTemplateDag(List<TemplateStepNode> steps) {
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException(
                    "At least one interactive template step is required");
        }

        Map<String, TemplateStepNode> nodesById = new LinkedHashMap<>();
        for (TemplateStepNode step : steps) {
            if (step == null) {
                throw new IllegalArgumentException("Template step must not be null");
            }
            String stepId = validateIdentifier("stepId", step.stepId());
            if (step.title() == null || step.title().isBlank()) {
                throw new IllegalArgumentException(
                        "Step title must not be blank for step: " + stepId);
            }
            if (nodesById.containsKey(stepId)) {
                throw new IllegalArgumentException("Duplicate template stepId: " + stepId);
            }
            nodesById.put(stepId, step);
        }

        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adjacency = new HashMap<>();
        for (String stepId : nodesById.keySet()) {
            inDegree.put(stepId, 0);
            adjacency.put(stepId, new ArrayList<>());
        }

        for (Map.Entry<String, TemplateStepNode> entry : nodesById.entrySet()) {
            String stepId = entry.getKey();
            TemplateStepNode node = entry.getValue();
            List<String> deps = node.dependsOn();
            java.util.Set<String> seenDeps = new java.util.HashSet<>();
            for (String rawDep : deps) {
                if (rawDep == null || rawDep.isBlank()) {
                    throw new IllegalArgumentException(
                            "Blank dependency declared in step: " + stepId);
                }
                String dep = rawDep.trim();
                if (!nodesById.containsKey(dep)) {
                    throw new IllegalArgumentException(
                            "Unknown step dependency '"
                                    + dep
                                    + "' referenced by step '"
                                    + stepId
                                    + "'");
                }
                if (seenDeps.add(dep)) {
                    adjacency.get(dep).add(stepId);
                    inDegree.put(stepId, inDegree.get(stepId) + 1);
                }
            }
        }

        PriorityQueue<String> ready = new PriorityQueue<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.offer(entry.getKey());
            }
        }

        List<String> ordered = new ArrayList<>(nodesById.size());
        while (!ready.isEmpty()) {
            String current = ready.poll();
            ordered.add(current);
            List<String> dependents = adjacency.get(current);
            Collections.sort(dependents);
            for (String dependent : dependents) {
                int remaining = inDegree.get(dependent) - 1;
                inDegree.put(dependent, remaining);
                if (remaining == 0) {
                    ready.offer(dependent);
                }
            }
        }

        if (ordered.size() != nodesById.size()) {
            throw new IllegalArgumentException(
                    "Cyclic dependency detected in interactive template step DAG");
        }

        String manifestSha256 = computeTemplateManifestSha256(ordered, nodesById);
        return new ValidatedTemplateDag(List.copyOf(ordered), manifestSha256);
    }

    private void enforceRateLimit(String tenantId) {
        AdaptiveTokenBucket bucket =
                rateBucketsByTenant.computeIfAbsent(
                        tenantId,
                        ignored ->
                                new AdaptiveTokenBucket(
                                        bucketCapacity, bucketRefillPerSecond, System.nanoTime()));
        long retryAfterSeconds = bucket.tryConsume(System.nanoTime());
        if (retryAfterSeconds > 0L) {
            throw new RateLimitExceededException(
                    "RATE_LIMIT_EXCEEDED: per-tenant token bucket exhausted", retryAfterSeconds);
        }
    }

    private OnboardingEventRecord buildCloudEvent(
            String onboardingId,
            PlatformAuthPrincipal principal,
            String templateKey,
            String fromStage,
            String toStage,
            long version,
            String templateSha256,
            Instant occurredAt,
            String note) {
        String eventId = "evt_" + UUID.randomUUID();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("onboardingId", onboardingId);
        data.put("templateKey", templateKey);
        data.put("fromStage", fromStage);
        data.put("toStage", toStage);
        data.put("version", version);
        data.put("templateSha256", templateSha256);
        data.put("actorId", principal.principalId());
        data.put("correlationId", principal.correlationId());
        if (note != null && !note.isBlank()) {
            data.put("note", note.trim());
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("specversion", CLOUDEVENT_SPEC_VERSION);
        envelope.put("id", eventId);
        envelope.put("type", CLOUDEVENT_TYPE);
        envelope.put("source", CLOUDEVENT_SOURCE);
        envelope.put("subject", onboardingId);
        envelope.put("time", occurredAt.toString());
        envelope.put("datacontenttype", "application/json");
        envelope.put("tenantid", principal.tenantId());
        envelope.put("data", data);

        String cloudEventJson;
        try {
            cloudEventJson = objectMapper.writeValueAsString(envelope);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize CloudEvents 1.0 envelope", ex);
        }

        return new OnboardingEventRecord(
                eventId,
                onboardingId,
                principal.tenantId(),
                CLOUDEVENT_TYPE,
                fromStage,
                toStage,
                cloudEventJson,
                principal.principalId(),
                occurredAt);
    }

    private void broadcastCloudEvent(String tenantId, OnboardingEventRecord event) {
        CopyOnWriteArrayList<SseEmitter> tenantEmitters = emittersByTenant.get(tenantId);
        if (tenantEmitters == null || tenantEmitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : tenantEmitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(event.eventId())
                                .name(CLOUDEVENT_TYPE)
                                .data(event.cloudEventJson()));
            } catch (IOException ex) {
                tenantEmitters.remove(emitter);
            }
        }
    }

    private String computeTemplateManifestSha256(
            List<String> orderedStepIds, Map<String, TemplateStepNode> nodesById) {
        List<Map<String, Object>> canonicalSteps = new ArrayList<>(orderedStepIds.size());
        for (String stepId : orderedStepIds) {
            TemplateStepNode node = nodesById.get(stepId);
            List<String> sortedDeps = node.dependsOn().stream().map(String::trim).sorted().toList();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("stepId", stepId);
            entry.put("title", node.title().trim());
            entry.put("dependsOn", sortedDeps);
            entry.put("config", new TreeMap<>(node.config()));
            canonicalSteps.add(entry);
        }
        try {
            return sha256Hex(objectMapper.writeValueAsString(canonicalSteps));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to hash template manifest", ex);
        }
    }

    private String computePayloadSha256(
            String templateKey,
            String sourceFormat,
            int importedItemCount,
            List<TemplateStepNode> steps,
            Map<String, Object> metadata) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("templateKey", templateKey);
        canonical.put("sourceFormat", sourceFormat);
        canonical.put("importedItemCount", importedItemCount);
        List<Map<String, Object>> stepList = new ArrayList<>();
        for (TemplateStepNode s : steps) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("stepId", s.stepId().trim());
            sm.put("title", s.title().trim());
            sm.put("dependsOn", s.dependsOn().stream().map(String::trim).sorted().toList());
            sm.put("config", new TreeMap<>(s.config()));
            stepList.add(sm);
        }
        canonical.put("steps", stepList);
        canonical.put("metadata", new TreeMap<>(metadata));
        try {
            return sha256Hex(objectMapper.writeValueAsString(canonical));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to hash onboarding payload", ex);
        }
    }

    private static String validateIdentifier(String fieldName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    fieldName + " contains invalid characters or exceeds 128 characters");
        }
        return trimmed;
    }

    private static long elapsedMillis(long startNanos) {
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
            throw new IllegalStateException("SHA-256 digest unavailable", ex);
        }
    }
}
