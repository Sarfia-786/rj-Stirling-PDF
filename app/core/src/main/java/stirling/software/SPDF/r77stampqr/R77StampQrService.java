package stirling.software.SPDF.r77stampqr;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.ApiErrorException;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.CreateStampQrAssetRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.CreateStampQrAssetResult;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.StampQrAssetRecord;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UpdateStampQrAssetRequest;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UsageEventRecord;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.UsageSummaryResponse;
import stirling.software.SPDF.r77stampqr.R77StampQrModels.VerifySealResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Business logic, HMAC-SHA256 seal integrity, validation, rate limiting, and SSE for R43-F77. */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R77StampQrService {

    public static final Set<String> VALID_ASSET_TYPES =
            Set.of("RUBBER_STAMP", "QR_CODE", "CORPORATE_SEAL", "WATERMARK");
    public static final Set<String> VALID_STATUSES =
            Set.of("DRAFT", "APPROVED", "DEPRECATED", "REVOKED");

    private static final int MIN_OPACITY = 5;
    private static final int MAX_OPACITY = 100;
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final R77StampQrRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final byte[] sealSecretKey;
    private final int maxRequestsPerWindow;
    private final Duration rateLimitWindow;

    private final ConcurrentHashMap<String, WindowCounter> rateWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> circuitFailures =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> tenantEmitters =
            new ConcurrentHashMap<>();

    @Autowired
    public R77StampQrService(
            R77StampQrRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r77.seal-hmac-secret:${stirling.documents.hmac-secret}}")
                    String sealSecret,
            @Value("${stirling.r77.rate-limit.max-requests:60}") int maxRequestsPerWindow) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                sealSecret,
                maxRequestsPerWindow,
                Duration.ofMinutes(1));
    }

    public R77StampQrService(
            R77StampQrRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            String sealSecret,
            int maxRequestsPerWindow,
            Duration rateLimitWindow) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (sealSecret == null || sealSecret.isBlank()) {
            throw new IllegalArgumentException("sealSecret must not be blank");
        }
        this.sealSecretKey = sealSecret.getBytes(StandardCharsets.UTF_8);
        this.maxRequestsPerWindow = Math.max(1, maxRequestsPerWindow);
        this.rateLimitWindow =
                Objects.requireNonNull(rateLimitWindow, "rateLimitWindow must not be null");
    }

    public CreateStampQrAssetResult createAsset(
            PlatformAuthPrincipal principal,
            String idempotencyKeyHeader,
            CreateStampQrAssetRequest request,
            String correlationId) {
        guardTenantAvailability(principal.tenantId());
        if (request == null) {
            throw new ApiErrorException(422, "INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                (idempotencyKeyHeader == null || idempotencyKeyHeader.isBlank())
                        ? "auto-" + UUID.randomUUID()
                        : idempotencyKeyHeader.trim();
        if (idempotencyKey.length() > 255) {
            throw new ApiErrorException(
                    422, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key exceeds 255 characters");
        }

        String assetName = requireNonBlank(request.assetName(), "assetName", 255);
        String assetType = normalizeAndValidateAssetType(request.assetType());
        String payloadTemplate =
                requireNonBlank(request.payloadTemplate(), "payloadTemplate", 2048);
        int opacityPercent =
                request.opacityPercent() == null ? 100 : validateOpacity(request.opacityPercent());
        boolean includeTimestamp = Boolean.TRUE.equals(request.includeTimestamp());
        String status =
                request.status() == null || request.status().isBlank()
                        ? "DRAFT"
                        : normalizeAndValidateStatus(request.status());

        String payloadSha256 =
                computePayloadSha256(
                        assetName,
                        assetType,
                        payloadTemplate,
                        opacityPercent,
                        includeTimestamp,
                        status);

        Optional<StampQrAssetRecord> existing =
                repository.findByTenantAndIdempotencyKey(principal.tenantId(), idempotencyKey);
        if (existing.isPresent()) {
            StampQrAssetRecord found = existing.get();
            if (constantTimeEquals(found.payloadSha256(), payloadSha256)) {
                return new CreateStampQrAssetResult(found, true);
            }
            throw new ApiErrorException(
                    409,
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key was already used with a different asset payload");
        }

        String id =
                (request.id() == null || request.id().isBlank())
                        ? "sqr_" + UUID.randomUUID().toString().replace("-", "")
                        : request.id().trim();
        if (id.length() > 128) {
            throw new ApiErrorException(422, "INVALID_ID", "Asset id exceeds 128 characters");
        }

        Instant now = clock.instant();
        String sealHmac =
                computeSealHmac(
                        principal.tenantId(),
                        id,
                        assetType,
                        payloadTemplate,
                        opacityPercent,
                        includeTimestamp);

        StampQrAssetRecord record =
                new StampQrAssetRecord(
                        id,
                        principal.tenantId(),
                        idempotencyKey,
                        assetName,
                        assetType,
                        payloadTemplate,
                        opacityPercent,
                        includeTimestamp,
                        sealHmac,
                        status,
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        repository.insertAsset(record);
        UsageEventRecord usage =
                new UsageEventRecord(
                        "use_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        record.id(),
                        "CREATE_ASSET",
                        principal.principalId(),
                        idempotencyKey,
                        record.opacityPercent(),
                        201,
                        "ASSET_CREATED",
                        safeCorrelationId(correlationId),
                        now);
        repository.insertUsageEvent(usage);
        emitEvent(principal.tenantId(), "ASSET_CREATED", record);
        return new CreateStampQrAssetResult(record, false);
    }

    public List<StampQrAssetRecord> listAssets(
            PlatformAuthPrincipal principal,
            String status,
            String assetType,
            Integer limit,
            Integer offset) {
        guardTenantAvailability(principal.tenantId());
        String statusFilter =
                (status == null || status.isBlank()) ? null : normalizeAndValidateStatus(status);
        String typeFilter =
                (assetType == null || assetType.isBlank())
                        ? null
                        : normalizeAndValidateAssetType(assetType);
        int safeLimit = clampLimit(limit);
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        return repository.listByTenant(
                principal.tenantId(), statusFilter, typeFilter, safeLimit, safeOffset);
    }

    public StampQrAssetRecord getAsset(PlatformAuthPrincipal principal, String id) {
        guardTenantAvailability(principal.tenantId());
        return repository
                .findByTenantAndId(principal.tenantId(), id)
                .orElseThrow(
                        () ->
                                new ApiErrorException(
                                        404, "ASSET_NOT_FOUND", "Stamp/QR asset not found: " + id));
    }

    public StampQrAssetRecord updateAsset(
            PlatformAuthPrincipal principal,
            String id,
            UpdateStampQrAssetRequest request,
            String correlationId) {
        guardTenantAvailability(principal.tenantId());
        if (request == null || request.expectedVersion() == null) {
            throw new ApiErrorException(
                    422, "MISSING_VERSION", "expectedVersion is required for updates");
        }

        StampQrAssetRecord current =
                repository
                        .findByTenantAndId(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new ApiErrorException(
                                                404,
                                                "ASSET_NOT_FOUND",
                                                "Stamp/QR asset not found: " + id));

        if (current.version() != request.expectedVersion()) {
            throw new ApiErrorException(
                    409,
                    "VERSION_CONFLICT",
                    "Expected version "
                            + request.expectedVersion()
                            + " does not match current version "
                            + current.version());
        }

        String assetName =
                request.assetName() == null
                        ? current.assetName()
                        : requireNonBlank(request.assetName(), "assetName", 255);
        String payloadTemplate =
                request.payloadTemplate() == null
                        ? current.payloadTemplate()
                        : requireNonBlank(request.payloadTemplate(), "payloadTemplate", 2048);
        int opacityPercent =
                request.opacityPercent() == null
                        ? current.opacityPercent()
                        : validateOpacity(request.opacityPercent());
        boolean includeTimestamp =
                request.includeTimestamp() == null
                        ? current.includeTimestamp()
                        : request.includeTimestamp();
        String status =
                request.status() == null
                        ? current.status()
                        : normalizeAndValidateStatus(request.status());

        String payloadSha256 =
                computePayloadSha256(
                        assetName,
                        current.assetType(),
                        payloadTemplate,
                        opacityPercent,
                        includeTimestamp,
                        status);
        String sealHmac =
                computeSealHmac(
                        principal.tenantId(),
                        current.id(),
                        current.assetType(),
                        payloadTemplate,
                        opacityPercent,
                        includeTimestamp);

        Instant now = clock.instant();
        StampQrAssetRecord updated =
                new StampQrAssetRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        assetName,
                        current.assetType(),
                        payloadTemplate,
                        opacityPercent,
                        includeTimestamp,
                        sealHmac,
                        status,
                        payloadSha256,
                        current.version() + 1L,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        if (!repository.updateAssetWithOptimisticLock(updated, request.expectedVersion())) {
            throw new ApiErrorException(
                    409, "VERSION_CONFLICT", "Concurrent update detected for asset: " + id);
        }

        UsageEventRecord usage =
                new UsageEventRecord(
                        "use_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        updated.id(),
                        "UPDATE_ASSET",
                        principal.principalId(),
                        updated.idempotencyKey(),
                        updated.opacityPercent(),
                        200,
                        "ASSET_UPDATED",
                        safeCorrelationId(correlationId),
                        now);
        repository.insertUsageEvent(usage);
        emitEvent(principal.tenantId(), "ASSET_UPDATED", updated);
        return updated;
    }

    public void deleteAsset(PlatformAuthPrincipal principal, String id) {
        guardTenantAvailability(principal.tenantId());
        if (!repository.deleteByTenantAndId(principal.tenantId(), id)) {
            throw new ApiErrorException(404, "ASSET_NOT_FOUND", "Stamp/QR asset not found: " + id);
        }
        emitEvent(principal.tenantId(), "ASSET_DELETED", Map.of("id", id));
    }

    public VerifySealResponse verifySeal(
            PlatformAuthPrincipal principal, String id, String candidateSealHmac) {
        guardTenantAvailability(principal.tenantId());
        StampQrAssetRecord record = getAsset(principal, id);
        String computed =
                computeSealHmac(
                        record.tenantId(),
                        record.id(),
                        record.assetType(),
                        record.payloadTemplate(),
                        record.opacityPercent(),
                        record.includeTimestamp());
        String expected =
                (candidateSealHmac == null || candidateSealHmac.isBlank())
                        ? record.sealHmac()
                        : candidateSealHmac.trim();
        boolean valid = constantTimeEquals(computed, expected);
        return new VerifySealResponse(
                record.id(), record.tenantId(), valid, computed, expected, clock.instant());
    }

    public UsageSummaryResponse getUsage(PlatformAuthPrincipal principal, Integer limit) {
        guardTenantAvailability(principal.tenantId());
        long total = repository.countUsageByTenant(principal.tenantId());
        double avgOpacity = repository.averageOpacityByTenant(principal.tenantId());
        List<UsageEventRecord> recent =
                repository.listRecentUsage(principal.tenantId(), clampLimit(limit));
        return new UsageSummaryResponse(principal.tenantId(), total, avgOpacity, recent);
    }

    public SseEmitter openEventStream(PlatformAuthPrincipal principal) {
        guardTenantAvailability(principal.tenantId());
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
        CopyOnWriteArrayList<SseEmitter> list =
                tenantEmitters.computeIfAbsent(
                        principal.tenantId(), k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(e -> list.remove(emitter));
        return emitter;
    }

    public void recordCircuitFailure(String tenantId) {
        circuitFailures.computeIfAbsent(tenantId, k -> new AtomicInteger()).incrementAndGet();
    }

    public String computeSealHmac(
            String tenantId,
            String assetId,
            String assetType,
            String payloadTemplate,
            int opacityPercent,
            boolean includeTimestamp) {
        String canonical =
                tenantId
                        + "|"
                        + assetId
                        + "|"
                        + assetType
                        + "|"
                        + payloadTemplate
                        + "|"
                        + opacityPercent
                        + "|"
                        + includeTimestamp;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(sealSecretKey, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new ApiErrorException(
                    500, "SEAL_SIGNING_ERROR", "Failed to compute HMAC-SHA256 seal", false);
        }
    }

    private String computePayloadSha256(
            String assetName,
            String assetType,
            String payloadTemplate,
            int opacityPercent,
            boolean includeTimestamp,
            String status) {
        Map<String, Object> canonicalMap = new LinkedHashMap<>();
        canonicalMap.put("assetName", assetName);
        canonicalMap.put("assetType", assetType);
        canonicalMap.put("payloadTemplate", payloadTemplate);
        canonicalMap.put("opacityPercent", opacityPercent);
        canonicalMap.put("includeTimestamp", includeTimestamp);
        canonicalMap.put("status", status);
        try {
            byte[] json = objectMapper.writeValueAsBytes(canonicalMap);
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(sha256.digest(json));
        } catch (JacksonException | GeneralSecurityException ex) {
            throw new ApiErrorException(
                    500, "HASH_ERROR", "Failed to compute canonical payload SHA-256", false);
        }
    }

    private void guardTenantAvailability(String tenantId) {
        AtomicInteger failures = circuitFailures.get(tenantId);
        if (failures != null && failures.get() >= CIRCUIT_FAILURE_THRESHOLD) {
            throw new ApiErrorException(
                    503,
                    "CIRCUIT_OPEN",
                    "Service temporarily unavailable for tenant due to repeated failures",
                    true);
        }

        Instant now = clock.instant();
        WindowCounter counter =
                rateWindows.compute(
                        tenantId,
                        (key, existing) -> {
                            if (existing == null
                                    || now.isAfter(existing.windowStart().plus(rateLimitWindow))) {
                                return new WindowCounter(now, new AtomicInteger(1));
                            }
                            existing.count().incrementAndGet();
                            return existing;
                        });
        if (counter.count().get() > maxRequestsPerWindow) {
            throw new ApiErrorException(
                    429, "RATE_LIMITED", "Tenant rate limit exceeded for stamp/QR library", true);
        }
    }

    private void emitEvent(String tenantId, String eventType, Object payload) {
        CopyOnWriteArrayList<SseEmitter> list = tenantEmitters.get(tenantId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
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

    private static String normalizeAndValidateAssetType(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(422, "INVALID_ASSET_TYPE", "assetType is required");
        }
        String normalized = value.trim().toUpperCase();
        if (!VALID_ASSET_TYPES.contains(normalized)) {
            throw new ApiErrorException(
                    422, "INVALID_ASSET_TYPE", "assetType must be one of " + VALID_ASSET_TYPES);
        }
        return normalized;
    }

    private static String normalizeAndValidateStatus(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(422, "INVALID_STATUS", "status is required");
        }
        String normalized = value.trim().toUpperCase();
        if (!VALID_STATUSES.contains(normalized)) {
            throw new ApiErrorException(
                    422, "INVALID_STATUS", "status must be one of " + VALID_STATUSES);
        }
        return normalized;
    }

    private static int validateOpacity(int opacityPercent) {
        if (opacityPercent < MIN_OPACITY || opacityPercent > MAX_OPACITY) {
            throw new ApiErrorException(
                    422,
                    "INVALID_OPACITY",
                    "opacityPercent must be between " + MIN_OPACITY + " and " + MAX_OPACITY);
        }
        return opacityPercent;
    }

    private static String requireNonBlank(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new ApiErrorException(422, "INVALID_FIELD", fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ApiErrorException(
                    422, "INVALID_FIELD", fieldName + " exceeds max length " + maxLength);
        }
        return trimmed;
    }

    private static int clampLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static String safeCorrelationId(String correlationId) {
        return (correlationId == null || correlationId.isBlank())
                ? UUID.randomUUID().toString()
                : correlationId.trim();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private record WindowCounter(Instant windowStart, AtomicInteger count) {}
}
