package stirling.software.SPDF.r68fontflat;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import stirling.software.SPDF.r68fontflat.R68FontFlatModels.CreateProfileRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FlattenStrategy;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatException;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatProfileRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.FontFlatUsageRecord;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.OperationResult;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.ProfileStatus;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.TransitionRequest;
import stirling.software.SPDF.r68fontflat.R68FontFlatModels.UpdateProfileRequest;

import tools.jackson.databind.ObjectMapper;

/**
 * Production service for R43-F68 (Font Subset, Embed &amp; Outline Flattener). Handles validation,
 * idempotency, HMAC-SHA256 signing, SHA-256 payload digests, optimistic concurrency, lifecycle
 * transitions, and usage auditing.
 */
@Service
public class R68FontFlatService {

    private static final int DEFAULT_LIST_LIMIT = 100;
    private static final int MAX_LIST_LIMIT = 500;
    private static final String DEFAULT_HMAC_KEY =
            "r68-font-flat-hmac-signing-key-change-in-production";

    private final R68FontFlatRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKeyBytes;

    @Autowired
    public R68FontFlatService(
            R68FontFlatRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r68fontflat.hmac-key:" + DEFAULT_HMAC_KEY + "}") String hmacKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.isBlank()) {
            throw new IllegalArgumentException("hmacKey must not be blank");
        }
        this.hmacKeyBytes = hmacKey.trim().getBytes(StandardCharsets.UTF_8);
    }

    public OperationResult createProfile(
            String tenantId,
            String actorId,
            String correlationId,
            String headerIdempotencyKey,
            CreateProfileRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(actorId, "actorId");
        if (request == null) {
            throw new FontFlatException(400, "INVALID_REQUEST", "Request body must not be null");
        }

        String idempotencyKey =
                resolveIdempotencyKey(headerIdempotencyKey, request.idempotencyKey());
        String profileName = normalizeProfileName(request.profileName());
        FlattenStrategy strategy =
                request.flattenStrategy() == null
                        ? FlattenStrategy.SUBSET_EMBED
                        : request.flattenStrategy();
        int subsetPct = request.subsetThresholdPct() == null ? 35 : request.subsetThresholdPct();
        validateSubsetThreshold(subsetPct);
        boolean preserveCjkCid = request.preserveCjkCid() == null || request.preserveCjkCid();
        boolean stripUnusedGlyphs =
                request.stripUnusedGlyphs() == null || request.stripUnusedGlyphs();

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        profileName,
                        strategy,
                        subsetPct,
                        preserveCjkCid,
                        stripUnusedGlyphs,
                        ProfileStatus.DRAFT);

        Optional<FontFlatProfileRecord> existing =
                repository.findByIdempotencyKey(tenantId, idempotencyKey);
        if (existing.isPresent()) {
            FontFlatProfileRecord prior = existing.get();
            if (!prior.payloadSha256().equals(payloadSha256)) {
                throw new FontFlatException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key was already used with a different request payload");
            }
            recordUsage(
                    tenantId,
                    prior.id(),
                    "CREATE_REPLAY",
                    actorId,
                    idempotencyKey,
                    prior.subsetThresholdPct(),
                    200,
                    "PROFILE_REPLAYED",
                    correlationId);
            return new OperationResult(prior, true, correlationId);
        }

        Instant now = Instant.now();
        String profileId = "fnt_" + UUID.randomUUID().toString().replace("-", "");
        String fontHmac =
                computeFontHmac(
                        profileId,
                        tenantId,
                        strategy,
                        subsetPct,
                        preserveCjkCid,
                        stripUnusedGlyphs,
                        payloadSha256);

        FontFlatProfileRecord created =
                new FontFlatProfileRecord(
                        profileId,
                        tenantId,
                        idempotencyKey,
                        profileName,
                        strategy,
                        subsetPct,
                        preserveCjkCid,
                        stripUnusedGlyphs,
                        fontHmac,
                        ProfileStatus.DRAFT,
                        payloadSha256,
                        1L,
                        actorId,
                        now,
                        now);

        repository.insertProfile(created);
        recordUsage(
                tenantId,
                created.id(),
                "CREATE",
                actorId,
                idempotencyKey,
                created.subsetThresholdPct(),
                201,
                "PROFILE_CREATED",
                correlationId);
        return new OperationResult(created, false, correlationId);
    }

    public FontFlatProfileRecord getProfile(
            String tenantId, String profileId, String actorId, String correlationId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(profileId, "profileId");
        FontFlatProfileRecord profile =
                repository
                        .findById(tenantId, profileId)
                        .orElseThrow(
                                () ->
                                        new FontFlatException(
                                                404,
                                                "PROFILE_NOT_FOUND",
                                                "Font flattener profile not found"));
        recordUsage(
                tenantId,
                profile.id(),
                "READ",
                actorId,
                null,
                profile.subsetThresholdPct(),
                200,
                "PROFILE_READ",
                correlationId);
        return profile;
    }

    public List<FontFlatProfileRecord> listProfiles(
            String tenantId, ProfileStatus status, FlattenStrategy strategy, Integer limit) {
        requireNonBlank(tenantId, "tenantId");
        int effectiveLimit = normalizeLimit(limit);
        return repository.listProfiles(tenantId, status, strategy, effectiveLimit);
    }

    public FontFlatProfileRecord updateProfile(
            String tenantId,
            String profileId,
            String actorId,
            String correlationId,
            UpdateProfileRequest request) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(profileId, "profileId");
        if (request == null) {
            throw new FontFlatException(400, "INVALID_REQUEST", "Update request must not be null");
        }

        FontFlatProfileRecord current =
                repository
                        .findById(tenantId, profileId)
                        .orElseThrow(
                                () ->
                                        new FontFlatException(
                                                404,
                                                "PROFILE_NOT_FOUND",
                                                "Font flattener profile not found"));

        long expectedVersion =
                request.expectedVersion() == null ? current.version() : request.expectedVersion();
        if (expectedVersion != current.version()) {
            throw new FontFlatException(
                    409,
                    "VERSION_CONFLICT",
                    "Expected version "
                            + expectedVersion
                            + " does not match current version "
                            + current.version());
        }

        String profileName =
                request.profileName() == null
                        ? current.profileName()
                        : normalizeProfileName(request.profileName());
        FlattenStrategy strategy =
                request.flattenStrategy() == null
                        ? current.flattenStrategy()
                        : request.flattenStrategy();
        int subsetPct =
                request.subsetThresholdPct() == null
                        ? current.subsetThresholdPct()
                        : request.subsetThresholdPct();
        validateSubsetThreshold(subsetPct);
        boolean preserveCjkCid =
                request.preserveCjkCid() == null
                        ? current.preserveCjkCid()
                        : request.preserveCjkCid();
        boolean stripUnusedGlyphs =
                request.stripUnusedGlyphs() == null
                        ? current.stripUnusedGlyphs()
                        : request.stripUnusedGlyphs();
        ProfileStatus nextStatus = request.status() == null ? current.status() : request.status();

        if (nextStatus != current.status()) {
            validateTransition(current.status(), nextStatus);
        }

        String payloadSha256 =
                computePayloadSha256(
                        tenantId,
                        profileName,
                        strategy,
                        subsetPct,
                        preserveCjkCid,
                        stripUnusedGlyphs,
                        nextStatus);
        String fontHmac =
                computeFontHmac(
                        current.id(),
                        tenantId,
                        strategy,
                        subsetPct,
                        preserveCjkCid,
                        stripUnusedGlyphs,
                        payloadSha256);

        FontFlatProfileRecord updated =
                new FontFlatProfileRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        profileName,
                        strategy,
                        subsetPct,
                        preserveCjkCid,
                        stripUnusedGlyphs,
                        fontHmac,
                        nextStatus,
                        payloadSha256,
                        current.version() + 1L,
                        current.createdBy(),
                        current.createdAt(),
                        Instant.now());

        if (!repository.updateProfileOptimistic(updated, expectedVersion)) {
            throw new FontFlatException(
                    409,
                    "VERSION_CONFLICT",
                    "Profile was concurrently modified; please retry with the latest version");
        }

        recordUsage(
                tenantId,
                updated.id(),
                "UPDATE",
                actorId,
                null,
                updated.subsetThresholdPct(),
                200,
                "PROFILE_UPDATED",
                correlationId);
        return updated;
    }

    public FontFlatProfileRecord transitionStatus(
            String tenantId,
            String profileId,
            String actorId,
            String correlationId,
            TransitionRequest request) {
        if (request == null || request.targetStatus() == null) {
            throw new FontFlatException(400, "INVALID_TRANSITION", "targetStatus must be provided");
        }
        return updateProfile(
                tenantId,
                profileId,
                actorId,
                correlationId,
                new UpdateProfileRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        request.targetStatus(),
                        request.expectedVersion()));
    }

    public void deleteProfile(
            String tenantId, String profileId, String actorId, String correlationId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(profileId, "profileId");
        boolean deleted = repository.deleteProfile(tenantId, profileId);
        if (!deleted) {
            throw new FontFlatException(
                    404, "PROFILE_NOT_FOUND", "Font flattener profile not found");
        }
    }

    public List<FontFlatUsageRecord> listUsage(String tenantId, String profileId, Integer limit) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(profileId, "profileId");
        // Confirm the profile belongs to this tenant before returning usage audit entries.
        repository
                .findById(tenantId, profileId)
                .orElseThrow(
                        () ->
                                new FontFlatException(
                                        404,
                                        "PROFILE_NOT_FOUND",
                                        "Font flattener profile not found"));
        return repository.listUsageByProfile(tenantId, profileId, normalizeLimit(limit));
    }

    public boolean verifyFontHmac(FontFlatProfileRecord profile) {
        Objects.requireNonNull(profile, "profile must not be null");
        String expected =
                computeFontHmac(
                        profile.id(),
                        profile.tenantId(),
                        profile.flattenStrategy(),
                        profile.subsetThresholdPct(),
                        profile.preserveCjkCid(),
                        profile.stripUnusedGlyphs(),
                        profile.payloadSha256());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                profile.fontHmac().getBytes(StandardCharsets.UTF_8));
    }

    private void recordUsage(
            String tenantId,
            String profileId,
            String operation,
            String actorId,
            String idempotencyKey,
            Integer subsetThresholdPct,
            int httpStatus,
            String eventType,
            String correlationId) {
        FontFlatUsageRecord usage =
                new FontFlatUsageRecord(
                        "fnu_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        profileId,
                        operation,
                        actorId,
                        idempotencyKey,
                        subsetThresholdPct,
                        httpStatus,
                        eventType,
                        correlationId == null || correlationId.isBlank()
                                ? UUID.randomUUID().toString()
                                : correlationId,
                        Instant.now());
        repository.insertUsage(usage);
    }

    private String computePayloadSha256(
            String tenantId,
            String profileName,
            FlattenStrategy strategy,
            int subsetThresholdPct,
            boolean preserveCjkCid,
            boolean stripUnusedGlyphs,
            ProfileStatus status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("tenantId", tenantId);
        canonical.put("profileName", profileName);
        canonical.put("flattenStrategy", strategy.name());
        canonical.put("subsetThresholdPct", subsetThresholdPct);
        canonical.put("preserveCjkCid", preserveCjkCid);
        canonical.put("stripUnusedGlyphs", stripUnusedGlyphs);
        canonical.put("status", status.name());
        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(canonical);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(jsonBytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", ex);
        } catch (RuntimeException ex) {
            throw new FontFlatException(
                    500, "SERIALIZATION_FAILED", "Failed to canonicalize payload digest", ex);
        }
    }

    private String computeFontHmac(
            String profileId,
            String tenantId,
            FlattenStrategy strategy,
            int subsetThresholdPct,
            boolean preserveCjkCid,
            boolean stripUnusedGlyphs,
            String payloadSha256) {
        String message =
                profileId
                        + "|"
                        + tenantId
                        + "|"
                        + strategy.name()
                        + "|"
                        + subsetThresholdPct
                        + "|"
                        + preserveCjkCid
                        + "|"
                        + stripUnusedGlyphs
                        + "|"
                        + payloadSha256;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 computation failed", ex);
        }
    }

    private static void validateTransition(ProfileStatus from, ProfileStatus to) {
        boolean allowed =
                switch (from) {
                    case DRAFT -> to == ProfileStatus.PROCESSED || to == ProfileStatus.ARCHIVED;
                    case PROCESSED -> to == ProfileStatus.VERIFIED || to == ProfileStatus.ARCHIVED;
                    case VERIFIED -> to == ProfileStatus.ARCHIVED;
                    case ARCHIVED -> false;
                };
        if (!allowed) {
            throw new FontFlatException(
                    409,
                    "INVALID_STATUS_TRANSITION",
                    "Cannot transition font flattener profile from " + from + " to " + to);
        }
    }

    private static String resolveIdempotencyKey(String headerKey, String bodyKey) {
        String key = (headerKey != null && !headerKey.isBlank()) ? headerKey : bodyKey;
        if (key == null || key.isBlank()) {
            throw new FontFlatException(
                    400,
                    "MISSING_IDEMPOTENCY_KEY",
                    "Idempotency-Key header or request.idempotencyKey is required");
        }
        String trimmed = key.trim();
        if (trimmed.length() > 128) {
            throw new FontFlatException(
                    400, "INVALID_IDEMPOTENCY_KEY", "Idempotency key must not exceed 128 chars");
        }
        return trimmed;
    }

    private static String normalizeProfileName(String name) {
        if (name == null || name.isBlank()) {
            throw new FontFlatException(
                    400, "INVALID_PROFILE_NAME", "profileName must not be blank");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 255) {
            throw new FontFlatException(
                    400, "INVALID_PROFILE_NAME", "profileName must not exceed 255 characters");
        }
        return trimmed;
    }

    private static void validateSubsetThreshold(int pct) {
        if (pct < 1 || pct > 100) {
            throw new FontFlatException(
                    400,
                    "INVALID_SUBSET_THRESHOLD",
                    "subsetThresholdPct must be between 1 and 100 inclusive");
        }
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIST_LIMIT;
        }
        return Math.min(limit, MAX_LIST_LIMIT);
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new FontFlatException(
                    400, "INVALID_FIELD", fieldName + " must not be null or blank");
        }
    }
}
