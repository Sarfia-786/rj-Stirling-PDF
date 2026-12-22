package stirling.software.SPDF.r33i18n;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.r33i18n.R33I18nModels.CloudEventEnvelope;
import stirling.software.SPDF.r33i18n.R33I18nModels.ComplianceRegime;
import stirling.software.SPDF.r33i18n.R33I18nModels.CreatePackRequest;
import stirling.software.SPDF.r33i18n.R33I18nModels.CreatePackResult;
import stirling.software.SPDF.r33i18n.R33I18nModels.DeletePackResult;
import stirling.software.SPDF.r33i18n.R33I18nModels.I18nCompliancePack;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33ConflictException;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33NotFoundException;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33RateLimitException;
import stirling.software.SPDF.r33i18n.R33I18nModels.R33ValidationException;
import stirling.software.SPDF.r33i18n.R33I18nModels.TextDirection;
import stirling.software.SPDF.r33i18n.R33I18nModels.UpdatePackRequest;
import stirling.software.SPDF.r33i18n.R33I18nModels.UpdatePackResult;
import stirling.software.SPDF.r33i18n.R33I18nModels.UsageEntry;
import stirling.software.SPDF.r33i18n.R33I18nModels.UsageSummary;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Core service for R43-F33 (Full i18n, RTL &amp; Regional Compliance Pack). Enforces locale
 * normalization, RTL auto-detection, compliance regime &amp; retention validation, SHA-256 bundle
 * digest integrity, per-tenant sliding-window rate limiting, idempotent creation, optimistic
 * locking, immutable usage ledgering, CloudEvents 1.0 emission, and tenant-scoped SSE fan-out.
 */
@Service
public class R33I18nService {

    private static final Pattern BCP47_PATTERN =
            Pattern.compile("^[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})*$");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private static final int DEFAULT_RATE_LIMIT_MAX_REQUESTS = 120;
    private static final long DEFAULT_RATE_LIMIT_WINDOW_MS = 60_000L;
    private static final long SSE_TIMEOUT_MS = 300_000L;

    private final R33I18nRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int rateLimitMaxRequests;
    private final long rateLimitWindowMs;

    private final Map<String, Deque<Long>> rateLimitWindows = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> sseEmittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R33I18nService(R33I18nRepository repository, ObjectMapper objectMapper) {
        this(
                repository,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_MAX_REQUESTS,
                DEFAULT_RATE_LIMIT_WINDOW_MS);
    }

    public R33I18nService(
            R33I18nRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            int rateLimitMaxRequests,
            long rateLimitWindowMs) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitMaxRequests = Math.max(1, rateLimitMaxRequests);
        this.rateLimitWindowMs = Math.max(1_000L, rateLimitWindowMs);
    }

    public CreatePackResult createPack(
            String tenantId, String actorId, String headerIdempotencyKey, CreatePackRequest req) {
        enforceRateLimit(tenantId);
        if (req == null) {
            throw new R33ValidationException("INVALID_REQUEST", "Request body is required");
        }

        String idempotencyKey =
                (headerIdempotencyKey != null && !headerIdempotencyKey.isBlank())
                        ? headerIdempotencyKey.trim()
                        : (req.idempotencyKey() != null && !req.idempotencyKey().isBlank()
                                ? req.idempotencyKey().trim()
                                : UUID.randomUUID().toString());
        if (idempotencyKey.length() > 255) {
            throw new R33ValidationException(
                    "INVALID_IDEMPOTENCY_KEY", "idempotencyKey must not exceed 255 characters");
        }

        String locale = normalizeAndValidateLocale(req.locale());
        String direction = detectDirection(locale).name();
        String regime = ComplianceRegime.parseStrict(req.complianceRegime()).name();
        String residencyRegion = validateResidencyRegion(req.residencyRegion());
        int retentionDays = validateRetentionDays(req.retentionDays());
        String status = normalizeAndValidateStatus(req.status(), "ACTIVE");
        String bundleSha256 =
                resolveBundleSha256(
                        req.bundleContent(),
                        req.bundleSha256(),
                        locale,
                        regime,
                        residencyRegion,
                        retentionDays);
        String payloadSha256 =
                computePayloadSha256(
                        locale,
                        direction,
                        regime,
                        residencyRegion,
                        retentionDays,
                        bundleSha256,
                        status);

        Optional<I18nCompliancePack> existingOpt =
                repository.findByIdempotencyKey(tenantId, idempotencyKey);
        if (existingOpt.isPresent()) {
            I18nCompliancePack existing = existingOpt.get();
            if (!existing.payloadSha256().equals(payloadSha256)) {
                throw new R33ConflictException(
                        "IDEMPOTENCY_KEY_CONFLICT",
                        "Idempotency key '"
                                + idempotencyKey
                                + "' was already used with a different payload");
            }
            CloudEventEnvelope replayEvent = buildCloudEvent("replayed", existing, actorId);
            recordUsage(
                    tenantId,
                    existing.id(),
                    "CREATE_REPLAY",
                    actorId,
                    locale,
                    regime,
                    replayEvent.id());
            return new CreatePackResult(existing, true, replayEvent);
        }

        Instant now = clock.instant();
        String packId = "i18n_pack_" + UUID.randomUUID().toString().replace("-", "");
        I18nCompliancePack pack =
                new I18nCompliancePack(
                        packId,
                        tenantId,
                        idempotencyKey,
                        locale,
                        direction,
                        regime,
                        residencyRegion,
                        retentionDays,
                        bundleSha256,
                        status,
                        payloadSha256,
                        1L,
                        actorId,
                        now,
                        now);

        I18nCompliancePack persisted = repository.insertPack(pack);
        CloudEventEnvelope event = buildCloudEvent("created", persisted, actorId);
        recordUsage(tenantId, persisted.id(), "CREATE", actorId, locale, regime, event.id());
        publishSseEvent(tenantId, event);
        return new CreatePackResult(persisted, false, event);
    }

    public List<I18nCompliancePack> listPacks(
            String tenantId,
            String actorId,
            String localeFilter,
            String regimeFilter,
            String statusFilter,
            int limit,
            int offset) {
        enforceRateLimit(tenantId);
        int boundedLimit = Math.min(Math.max(limit, 1), 200);
        int boundedOffset = Math.max(offset, 0);
        List<I18nCompliancePack> packs =
                repository.listByTenant(
                        tenantId,
                        localeFilter,
                        regimeFilter,
                        statusFilter,
                        boundedLimit,
                        boundedOffset);
        recordUsage(
                tenantId,
                null,
                "LIST",
                actorId,
                localeFilter,
                regimeFilter,
                UUID.randomUUID().toString());
        return packs;
    }

    public I18nCompliancePack getPack(String tenantId, String actorId, String id) {
        enforceRateLimit(tenantId);
        I18nCompliancePack pack =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new R33NotFoundException(
                                                "i18n compliance pack not found: " + id));
        recordUsage(
                tenantId,
                pack.id(),
                "GET",
                actorId,
                pack.locale(),
                pack.complianceRegime(),
                UUID.randomUUID().toString());
        return pack;
    }

    public UpdatePackResult updatePack(
            String tenantId,
            String actorId,
            String id,
            Long headerExpectedVersion,
            UpdatePackRequest req) {
        enforceRateLimit(tenantId);
        if (req == null) {
            throw new R33ValidationException("INVALID_REQUEST", "Request body is required");
        }
        Long expectedVersion =
                req.expectedVersion() != null ? req.expectedVersion() : headerExpectedVersion;
        if (expectedVersion == null || expectedVersion < 1L) {
            throw new R33ValidationException(
                    "MISSING_EXPECTED_VERSION",
                    "expectedVersion (or If-Match header) >= 1 is required for optimistic locking");
        }

        I18nCompliancePack current =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new R33NotFoundException(
                                                "i18n compliance pack not found: " + id));
        if (current.version() != expectedVersion) {
            throw new R33ConflictException(
                    "OPTIMISTIC_LOCK_CONFLICT",
                    "Version conflict for pack "
                            + id
                            + ": expected "
                            + expectedVersion
                            + " but current is "
                            + current.version());
        }

        String locale =
                req.locale() != null ? normalizeAndValidateLocale(req.locale()) : current.locale();
        String direction = detectDirection(locale).name();
        String regime =
                req.complianceRegime() != null
                        ? ComplianceRegime.parseStrict(req.complianceRegime()).name()
                        : current.complianceRegime();
        String residencyRegion =
                req.residencyRegion() != null
                        ? validateResidencyRegion(req.residencyRegion())
                        : current.residencyRegion();
        int retentionDays =
                req.retentionDays() != null
                        ? validateRetentionDays(req.retentionDays())
                        : current.retentionDays();
        String status =
                req.status() != null
                        ? normalizeAndValidateStatus(req.status(), current.status())
                        : current.status();
        String bundleSha256 =
                (req.bundleContent() != null || req.bundleSha256() != null)
                        ? resolveBundleSha256(
                                req.bundleContent(),
                                req.bundleSha256(),
                                locale,
                                regime,
                                residencyRegion,
                                retentionDays)
                        : current.bundleSha256();
        String payloadSha256 =
                computePayloadSha256(
                        locale,
                        direction,
                        regime,
                        residencyRegion,
                        retentionDays,
                        bundleSha256,
                        status);

        I18nCompliancePack candidate =
                new I18nCompliancePack(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        locale,
                        direction,
                        regime,
                        residencyRegion,
                        retentionDays,
                        bundleSha256,
                        status,
                        payloadSha256,
                        current.version() + 1L,
                        current.createdBy(),
                        current.createdAt(),
                        clock.instant());

        I18nCompliancePack updated =
                repository
                        .updatePackOptimistic(candidate, expectedVersion)
                        .orElseThrow(
                                () ->
                                        new R33ConflictException(
                                                "OPTIMISTIC_LOCK_CONFLICT",
                                                "Concurrent update detected for pack " + id));

        CloudEventEnvelope event = buildCloudEvent("updated", updated, actorId);
        recordUsage(tenantId, updated.id(), "UPDATE", actorId, locale, regime, event.id());
        publishSseEvent(tenantId, event);
        return new UpdatePackResult(updated, event);
    }

    public DeletePackResult deletePack(String tenantId, String actorId, String id) {
        enforceRateLimit(tenantId);
        I18nCompliancePack existing =
                repository
                        .findById(tenantId, id)
                        .orElseThrow(
                                () ->
                                        new R33NotFoundException(
                                                "i18n compliance pack not found: " + id));
        boolean deleted = repository.softDeletePack(tenantId, id, clock.instant());
        if (!deleted) {
            throw new R33NotFoundException("i18n compliance pack not found: " + id);
        }

        I18nCompliancePack deletedSnapshot =
                new I18nCompliancePack(
                        existing.id(),
                        existing.tenantId(),
                        existing.idempotencyKey(),
                        existing.locale(),
                        existing.direction(),
                        existing.complianceRegime(),
                        existing.residencyRegion(),
                        existing.retentionDays(),
                        existing.bundleSha256(),
                        "DELETED",
                        existing.payloadSha256(),
                        existing.version() + 1L,
                        existing.createdBy(),
                        existing.createdAt(),
                        clock.instant());

        CloudEventEnvelope event = buildCloudEvent("deleted", deletedSnapshot, actorId);
        recordUsage(
                tenantId,
                existing.id(),
                "DELETE",
                actorId,
                existing.locale(),
                existing.complianceRegime(),
                event.id());
        publishSseEvent(tenantId, event);
        return new DeletePackResult(existing.id(), "DELETED", true, event);
    }

    public UsageSummary getUsage(String tenantId, int limit) {
        enforceRateLimit(tenantId);
        int boundedLimit = Math.min(Math.max(limit, 1), 500);
        List<UsageEntry> entries = repository.listUsage(tenantId, boundedLimit);
        long totalUnits = 0L;
        Map<String, Long> byOperation = new LinkedHashMap<>();
        Map<String, Long> byRegime = new LinkedHashMap<>();
        for (UsageEntry entry : entries) {
            totalUnits += entry.units();
            byOperation.merge(entry.operation(), (long) entry.units(), Long::sum);
            if (entry.complianceRegime() != null && !entry.complianceRegime().isBlank()) {
                byRegime.merge(entry.complianceRegime(), (long) entry.units(), Long::sum);
            }
        }
        return new UsageSummary(
                tenantId, entries.size(), totalUnits, byOperation, byRegime, entries);
    }

    public SseEmitter subscribeStream(String tenantId) {
        enforceRateLimit(tenantId);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list =
                sseEmittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            Map<String, Object> handshake = new LinkedHashMap<>();
            handshake.put("tenantId", tenantId);
            handshake.put("eventType", R33I18nModels.CLOUDEVENT_TYPE);
            handshake.put("connectedAt", clock.instant().toString());
            emitter.send(
                    SseEmitter.event()
                            .name("connected")
                            .id(UUID.randomUUID().toString())
                            .data(
                                    objectMapper.writeValueAsString(handshake),
                                    MediaType.APPLICATION_JSON));
        } catch (IOException | JacksonException ex) {
            cleanup.run();
        }
        return emitter;
    }

    public int activeSubscriberCount(String tenantId) {
        CopyOnWriteArrayList<SseEmitter> list = sseEmittersByTenant.get(tenantId);
        return list == null ? 0 : list.size();
    }

    public static TextDirection detectDirection(String locale) {
        String normalized = normalizeAndValidateLocale(locale);
        String primarySubtag = normalized.split("-", 2)[0].toLowerCase(Locale.ROOT);
        return R33I18nModels.RTL_LANGUAGE_PREFIXES.contains(primarySubtag)
                ? TextDirection.RTL
                : TextDirection.LTR;
    }

    public static String normalizeAndValidateLocale(String rawLocale) {
        if (rawLocale == null || rawLocale.isBlank()) {
            throw new R33ValidationException("INVALID_LOCALE", "locale is required");
        }
        String trimmed = rawLocale.trim();
        if (trimmed.length() > 32 || !BCP47_PATTERN.matcher(trimmed).matches()) {
            throw new R33ValidationException(
                    "INVALID_LOCALE",
                    "locale must be a valid BCP-47 tag (e.g., en-US, ar-SA, he-IL, fa-IR, ur-PK)");
        }
        String[] parts = trimmed.replace('_', '-').split("-");
        StringBuilder normalized = new StringBuilder(parts[0].toLowerCase(Locale.ROOT));
        for (int i = 1; i < parts.length; i++) {
            String part = parts[i];
            normalized.append('-');
            if (part.length() == 2) {
                normalized.append(part.toUpperCase(Locale.ROOT));
            } else if (part.length() == 4) {
                normalized.append(Character.toUpperCase(part.charAt(0)));
                normalized.append(part.substring(1).toLowerCase(Locale.ROOT));
            } else {
                normalized.append(part);
            }
        }
        return normalized.toString();
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private void enforceRateLimit(String tenantId) {
        long nowMs = clock.millis();
        Deque<Long> timestamps =
                rateLimitWindows.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            long cutoff = nowMs - rateLimitWindowMs;
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= rateLimitMaxRequests) {
                long oldest = timestamps.peekFirst();
                long retryAfterSec =
                        Math.max(1L, ((oldest + rateLimitWindowMs) - nowMs + 999L) / 1000L);
                throw new R33RateLimitException(
                        "Tenant rate limit exceeded ("
                                + rateLimitMaxRequests
                                + " requests per "
                                + (rateLimitWindowMs / 1000L)
                                + "s)",
                        retryAfterSec);
            }
            timestamps.addLast(nowMs);
        }
    }

    private void publishSseEvent(String tenantId, CloudEventEnvelope event) {
        CopyOnWriteArrayList<SseEmitter> emitters = sseEmittersByTenant.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(event);
        } catch (JacksonException ex) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(event.id())
                                .name(R33I18nModels.CLOUDEVENT_TYPE)
                                .data(serialized, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private CloudEventEnvelope buildCloudEvent(
            String action, I18nCompliancePack pack, String actorId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("packId", pack.id());
        data.put("tenantId", pack.tenantId());
        data.put("locale", pack.locale());
        data.put("direction", pack.direction());
        data.put("complianceRegime", pack.complianceRegime());
        data.put("residencyRegion", pack.residencyRegion());
        data.put("retentionDays", pack.retentionDays());
        data.put("bundleSha256", pack.bundleSha256());
        data.put("status", pack.status());
        data.put("version", pack.version());
        data.put("actorId", actorId);
        return new CloudEventEnvelope(
                R33I18nModels.CLOUDEVENT_SPEC_VERSION,
                UUID.randomUUID().toString(),
                R33I18nModels.CLOUDEVENT_SOURCE,
                R33I18nModels.CLOUDEVENT_TYPE,
                pack.id(),
                clock.instant().toString(),
                MediaType.APPLICATION_JSON_VALUE,
                data);
    }

    private void recordUsage(
            String tenantId,
            String packId,
            String operation,
            String actorId,
            String locale,
            String regime,
            String eventId) {
        UsageEntry entry =
                new UsageEntry(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        packId,
                        operation,
                        actorId,
                        locale,
                        regime,
                        1,
                        eventId,
                        clock.instant());
        repository.appendUsage(entry);
    }

    private static String validateResidencyRegion(String rawRegion) {
        if (rawRegion == null || rawRegion.isBlank()) {
            throw new R33ValidationException(
                    "INVALID_RESIDENCY_REGION", "residencyRegion is required");
        }
        String trimmed = rawRegion.trim();
        if (trimmed.length() > 64) {
            throw new R33ValidationException(
                    "INVALID_RESIDENCY_REGION", "residencyRegion must not exceed 64 characters");
        }
        return trimmed;
    }

    private static int validateRetentionDays(Integer retentionDays) {
        if (retentionDays == null
                || retentionDays < R33I18nModels.MIN_RETENTION_DAYS
                || retentionDays > R33I18nModels.MAX_RETENTION_DAYS) {
            throw new R33ValidationException(
                    "INVALID_RETENTION_DAYS",
                    "retentionDays must be between "
                            + R33I18nModels.MIN_RETENTION_DAYS
                            + " and "
                            + R33I18nModels.MAX_RETENTION_DAYS);
        }
        return retentionDays;
    }

    private static String normalizeAndValidateStatus(String rawStatus, String defaultStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return defaultStatus;
        }
        String normalized = rawStatus.trim().toUpperCase(Locale.ROOT);
        if (!R33I18nModels.ALLOWED_PACK_STATUSES.contains(normalized)) {
            throw new R33ValidationException(
                    "INVALID_STATUS",
                    "status must be one of " + R33I18nModels.ALLOWED_PACK_STATUSES);
        }
        return normalized;
    }

    private static String resolveBundleSha256(
            String bundleContent,
            String providedSha256,
            String locale,
            String regime,
            String residencyRegion,
            int retentionDays) {
        String normalizedProvided = null;
        if (providedSha256 != null && !providedSha256.isBlank()) {
            String trimmed = providedSha256.trim();
            if (!SHA256_HEX_PATTERN.matcher(trimmed).matches()) {
                throw new R33ValidationException(
                        "INVALID_BUNDLE_SHA256",
                        "bundleSha256 must be a valid 64-character hexadecimal SHA-256 digest");
            }
            normalizedProvided = trimmed.toLowerCase(Locale.ROOT);
        }

        if (bundleContent != null && !bundleContent.isEmpty()) {
            String computed = sha256Hex(bundleContent);
            if (normalizedProvided != null && !normalizedProvided.equals(computed)) {
                throw new R33ValidationException(
                        "BUNDLE_SHA256_MISMATCH",
                        "Provided bundleSha256 does not match SHA-256 digest of bundleContent");
            }
            return computed;
        }

        if (normalizedProvided != null) {
            return normalizedProvided;
        }

        return sha256Hex(locale + "|" + regime + "|" + residencyRegion + "|" + retentionDays);
    }

    private String computePayloadSha256(
            String locale,
            String direction,
            String regime,
            String residencyRegion,
            int retentionDays,
            String bundleSha256,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("locale", locale);
        canonical.put("direction", direction);
        canonical.put("complianceRegime", regime);
        canonical.put("residencyRegion", residencyRegion);
        canonical.put("retentionDays", retentionDays);
        canonical.put("bundleSha256", bundleSha256);
        canonical.put("status", status);
        try {
            return sha256Hex(objectMapper.writeValueAsString(canonical));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize canonical payload", ex);
        }
    }
}
