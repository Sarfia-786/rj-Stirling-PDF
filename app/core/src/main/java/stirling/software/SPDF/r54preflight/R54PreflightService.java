package stirling.software.SPDF.r54preflight;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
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

import stirling.software.SPDF.r54preflight.R54PreflightModels.ColorSpace;
import stirling.software.SPDF.r54preflight.R54PreflightModels.CreatePreflightRequest;
import stirling.software.SPDF.r54preflight.R54PreflightModels.EvaluatePreflightRequest;
import stirling.software.SPDF.r54preflight.R54PreflightModels.ImpositionMode;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightApiException;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightCreateResult;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightEvaluationResult;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightRecord;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightStatus;
import stirling.software.SPDF.r54preflight.R54PreflightModels.PreflightUsageRecord;
import stirling.software.SPDF.r54preflight.R54PreflightModels.UpdatePreflightRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Business logic service for R43-F54 Booklet, N-Up, Crop & Print Preflight. Enforces strict
 * validation, SHA-256 idempotency digests, HMAC-SHA256 preflight attestation signatures, optimistic
 * locking, and tenant-scoped audit logging.
 */
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stirling.documents.enabled",
        havingValue = "true")
@Service
public class R54PreflightService {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final R54PreflightRepository repository;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKey;

    @Autowired
    public R54PreflightService(
            R54PreflightRepository repository,
            ObjectMapper objectMapper,
            @Value("${stirling.r54.preflight.hmac-secret:${stirling.documents.hmac-secret}}")
                    String configuredSecret) {
        this(repository, objectMapper, resolveKeyBytes(configuredSecret));
    }

    public R54PreflightService(
            R54PreflightRepository repository, ObjectMapper objectMapper, byte[] hmacKey) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("Preflight HMAC key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
    }

    public PreflightCreateResult createPreflight(
            String tenantId, String actorId, String correlationId, CreatePreflightRequest request) {
        if (request == null) {
            throw new PreflightApiException(
                    400, "INVALID_REQUEST", "Request body is required", false);
        }
        String idempotencyKey =
                requireBoundedString(
                        request.idempotencyKey(),
                        "idempotencyKey",
                        R54PreflightModels.MAX_IDEMPOTENCY_KEY_LENGTH);
        String jobName =
                requireBoundedString(
                        request.jobName(), "jobName", R54PreflightModels.MAX_JOB_NAME_LENGTH);
        ImpositionMode impositionMode = ImpositionMode.parse(request.impositionMode());
        int bleedMm = requireBleedMm(request.bleedMm());
        ColorSpace colorSpace = ColorSpace.parse(request.colorSpace());
        int minImageDpi = requireMinImageDpi(request.minImageDpi());

        String payloadSha256 =
                computePayloadSha256(
                        jobName,
                        impositionMode.name(),
                        bleedMm,
                        colorSpace.name(),
                        minImageDpi,
                        PreflightStatus.READY.name());

        Optional<PreflightRecord> existingOpt =
                repository.findByIdempotencyKey(tenantId, idempotencyKey);
        if (existingOpt.isPresent()) {
            PreflightRecord existing = existingOpt.get();
            if (!MessageDigest.isEqual(
                    existing.payloadSha256().getBytes(StandardCharsets.UTF_8),
                    payloadSha256.getBytes(StandardCharsets.UTF_8))) {
                throw new PreflightApiException(
                        409,
                        "IDEMPOTENCY_CONFLICT",
                        "Idempotency key already used with a different payload",
                        false);
            }
            PreflightUsageRecord replayUsage =
                    new PreflightUsageRecord(
                            "usg_" + UUID.randomUUID().toString().replace("-", ""),
                            tenantId,
                            existing.id(),
                            "CREATE_REPLAY",
                            actorId,
                            idempotencyKey,
                            existing.minImageDpi(),
                            200,
                            "PREFLIGHT_CREATE_REPLAYED",
                            correlationId,
                            Instant.now());
            repository.recordUsage(replayUsage);
            return new PreflightCreateResult(existing, true);
        }

        Instant now = Instant.now();
        String id = "pf_" + UUID.randomUUID().toString().replace("-", "");
        String hmac =
                computePreflightHmac(
                        tenantId,
                        id,
                        impositionMode.name(),
                        bleedMm,
                        colorSpace.name(),
                        minImageDpi,
                        PreflightStatus.READY.name(),
                        payloadSha256,
                        1L);

        PreflightRecord record =
                new PreflightRecord(
                        id,
                        tenantId,
                        idempotencyKey,
                        jobName,
                        impositionMode.name(),
                        bleedMm,
                        colorSpace.name(),
                        minImageDpi,
                        hmac,
                        PreflightStatus.READY.name(),
                        payloadSha256,
                        1L,
                        actorId,
                        now,
                        now);

        PreflightUsageRecord usage =
                new PreflightUsageRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        id,
                        "CREATE",
                        actorId,
                        idempotencyKey,
                        minImageDpi,
                        201,
                        "PREFLIGHT_CREATED",
                        correlationId,
                        now);

        return new PreflightCreateResult(repository.insert(record, usage), false);
    }

    public PreflightRecord getPreflight(String tenantId, String id) {
        String validId = requireBoundedString(id, "id", 64);
        return repository
                .findById(tenantId, validId)
                .orElseThrow(
                        () ->
                                new PreflightApiException(
                                        404,
                                        "PREFLIGHT_NOT_FOUND",
                                        "Print preflight job not found",
                                        false));
    }

    public List<PreflightRecord> listPreflights(String tenantId, String statusFilter, int limit) {
        String normalizedStatus = null;
        if (statusFilter != null && !statusFilter.isBlank()) {
            normalizedStatus = PreflightStatus.parse(statusFilter).name();
        }
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return repository.listByTenant(tenantId, normalizedStatus, boundedLimit);
    }

    public PreflightRecord updatePreflight(
            String tenantId,
            String id,
            String actorId,
            String correlationId,
            UpdatePreflightRequest request) {
        if (request == null) {
            throw new PreflightApiException(
                    400, "INVALID_REQUEST", "Request body is required", false);
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1L) {
            throw new PreflightApiException(
                    400, "INVALID_VERSION", "expectedVersion must be >= 1", false);
        }

        PreflightRecord current = getPreflight(tenantId, id);
        if (current.version() != request.expectedVersion()) {
            throw new PreflightApiException(
                    409,
                    "VERSION_CONFLICT",
                    "Preflight record version mismatch; reload and retry",
                    true);
        }

        String jobName =
                request.jobName() == null
                        ? current.jobName()
                        : requireBoundedString(
                                request.jobName(),
                                "jobName",
                                R54PreflightModels.MAX_JOB_NAME_LENGTH);
        ImpositionMode impositionMode =
                request.impositionMode() == null
                        ? ImpositionMode.parse(current.impositionMode())
                        : ImpositionMode.parse(request.impositionMode());
        int bleedMm =
                request.bleedMm() == null ? current.bleedMm() : requireBleedMm(request.bleedMm());
        ColorSpace colorSpace =
                request.colorSpace() == null
                        ? ColorSpace.parse(current.colorSpace())
                        : ColorSpace.parse(request.colorSpace());
        int minImageDpi =
                request.minImageDpi() == null
                        ? current.minImageDpi()
                        : requireMinImageDpi(request.minImageDpi());
        PreflightStatus status =
                request.status() == null
                        ? PreflightStatus.parse(current.status())
                        : PreflightStatus.parse(request.status());

        long nextVersion = current.version() + 1L;
        Instant now = Instant.now();
        String payloadSha256 =
                computePayloadSha256(
                        jobName,
                        impositionMode.name(),
                        bleedMm,
                        colorSpace.name(),
                        minImageDpi,
                        status.name());
        String hmac =
                computePreflightHmac(
                        tenantId,
                        current.id(),
                        impositionMode.name(),
                        bleedMm,
                        colorSpace.name(),
                        minImageDpi,
                        status.name(),
                        payloadSha256,
                        nextVersion);

        PreflightRecord updated =
                new PreflightRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        jobName,
                        impositionMode.name(),
                        bleedMm,
                        colorSpace.name(),
                        minImageDpi,
                        hmac,
                        status.name(),
                        payloadSha256,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        PreflightUsageRecord usage =
                new PreflightUsageRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        current.id(),
                        "UPDATE",
                        actorId,
                        current.idempotencyKey(),
                        minImageDpi,
                        200,
                        "PREFLIGHT_UPDATED",
                        correlationId,
                        now);

        if (!repository.updateWithOptimisticLock(updated, request.expectedVersion(), usage)) {
            throw new PreflightApiException(
                    409,
                    "VERSION_CONFLICT",
                    "Preflight record was modified concurrently; reload and retry",
                    true);
        }
        return updated;
    }

    public PreflightEvaluationResult evaluatePreflight(
            String tenantId,
            String id,
            String actorId,
            String correlationId,
            EvaluatePreflightRequest request) {
        if (request == null) {
            throw new PreflightApiException(
                    400, "INVALID_REQUEST", "Request body is required", false);
        }
        if (request.detectedMinDpi() == null
                || request.detectedMinDpi() < 1
                || request.detectedMinDpi() > 4800) {
            throw new PreflightApiException(
                    400,
                    "INVALID_DETECTED_DPI",
                    "detectedMinDpi must be between 1 and 4800",
                    false);
        }

        PreflightRecord current = getPreflight(tenantId, id);
        List<String> findings = new ArrayList<>();

        if (request.detectedMinDpi() < current.minImageDpi()) {
            findings.add(
                    "IMAGE_DPI_BELOW_THRESHOLD: detected "
                            + request.detectedMinDpi()
                            + " dpi < required "
                            + current.minImageDpi()
                            + " dpi");
        }
        if (Boolean.FALSE.equals(request.fontsEmbedded())) {
            findings.add("FONTS_NOT_EMBEDDED: all fonts must be embedded for print output");
        }
        if (current.bleedMm() > 0 && Boolean.FALSE.equals(request.bleedVerified())) {
            findings.add(
                    "BLEED_BOX_UNVERIFIED: bleed margin of "
                            + current.bleedMm()
                            + " mm was not verified");
        }
        if (ColorSpace.CMYK_PDFX1A.name().equals(current.colorSpace())
                && Boolean.FALSE.equals(request.transparencyFlattened())) {
            findings.add("TRANSPARENCY_NOT_FLATTENED: CMYK_PDFX1A requires flattened transparency");
        }

        boolean passed = findings.isEmpty();
        PreflightStatus nextStatus = passed ? PreflightStatus.PASSED : PreflightStatus.FAILED;
        long nextVersion = current.version() + 1L;
        Instant now = Instant.now();

        String payloadSha256 =
                computePayloadSha256(
                        current.jobName(),
                        current.impositionMode(),
                        current.bleedMm(),
                        current.colorSpace(),
                        current.minImageDpi(),
                        nextStatus.name());
        String hmac =
                computePreflightHmac(
                        tenantId,
                        current.id(),
                        current.impositionMode(),
                        current.bleedMm(),
                        current.colorSpace(),
                        current.minImageDpi(),
                        nextStatus.name(),
                        payloadSha256,
                        nextVersion);

        PreflightRecord updated =
                new PreflightRecord(
                        current.id(),
                        tenantId,
                        current.idempotencyKey(),
                        current.jobName(),
                        current.impositionMode(),
                        current.bleedMm(),
                        current.colorSpace(),
                        current.minImageDpi(),
                        hmac,
                        nextStatus.name(),
                        payloadSha256,
                        nextVersion,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        String usageIdemKey =
                (request.idempotencyKey() == null || request.idempotencyKey().isBlank())
                        ? null
                        : request.idempotencyKey().trim();

        PreflightUsageRecord usage =
                new PreflightUsageRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        tenantId,
                        current.id(),
                        "EVALUATE",
                        actorId,
                        usageIdemKey,
                        current.minImageDpi(),
                        200,
                        passed ? "PREFLIGHT_PASSED" : "PREFLIGHT_FAILED",
                        correlationId,
                        now);

        if (!repository.updateWithOptimisticLock(updated, current.version(), usage)) {
            throw new PreflightApiException(
                    409,
                    "VERSION_CONFLICT",
                    "Preflight record was modified concurrently during evaluation",
                    true);
        }
        return new PreflightEvaluationResult(updated, passed, List.copyOf(findings));
    }

    public List<PreflightUsageRecord> listUsage(String tenantId, String preflightId, int limit) {
        PreflightRecord existing = getPreflight(tenantId, preflightId);
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return repository.listUsageByPreflight(tenantId, existing.id(), boundedLimit);
    }

    public void deletePreflight(String tenantId, String id) {
        String validId = requireBoundedString(id, "id", 64);
        boolean deleted = repository.deleteById(tenantId, validId);
        if (!deleted) {
            throw new PreflightApiException(
                    404, "PREFLIGHT_NOT_FOUND", "Print preflight job not found", false);
        }
    }

    public boolean verifyPreflightHmac(PreflightRecord record) {
        String expected =
                computePreflightHmac(
                        record.tenantId(),
                        record.id(),
                        record.impositionMode(),
                        record.bleedMm(),
                        record.colorSpace(),
                        record.minImageDpi(),
                        record.status(),
                        record.payloadSha256(),
                        record.version());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                record.preflightHmac().getBytes(StandardCharsets.UTF_8));
    }

    private String computePayloadSha256(
            String jobName,
            String impositionMode,
            int bleedMm,
            String colorSpace,
            int minImageDpi,
            String status) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("jobName", jobName);
        canonical.put("impositionMode", impositionMode);
        canonical.put("bleedMm", bleedMm);
        canonical.put("colorSpace", colorSpace);
        canonical.put("minImageDpi", minImageDpi);
        canonical.put("status", status);
        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(canonical);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(jsonBytes);
            return HEX.formatHex(digest);
        } catch (JacksonException | GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute payload SHA-256 digest", ex);
        }
    }

    private String computePreflightHmac(
            String tenantId,
            String id,
            String impositionMode,
            int bleedMm,
            String colorSpace,
            int minImageDpi,
            String status,
            String payloadSha256,
            long version) {
        String material =
                tenantId
                        + "|"
                        + id
                        + "|"
                        + impositionMode
                        + "|"
                        + bleedMm
                        + "|"
                        + colorSpace
                        + "|"
                        + minImageDpi
                        + "|"
                        + status
                        + "|"
                        + payloadSha256
                        + "|"
                        + version;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKey, HMAC_ALG));
            byte[] raw = mac.doFinal(material.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(raw);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String requireBoundedString(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new PreflightApiException(
                    400, "INVALID_" + fieldName.toUpperCase(), fieldName + " is required", false);
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new PreflightApiException(
                    400,
                    "INVALID_" + fieldName.toUpperCase(),
                    fieldName + " exceeds max length of " + maxLength,
                    false);
        }
        return trimmed;
    }

    private static int requireBleedMm(Integer bleedMm) {
        if (bleedMm == null
                || bleedMm < R54PreflightModels.MIN_BLEED_MM
                || bleedMm > R54PreflightModels.MAX_BLEED_MM) {
            throw new PreflightApiException(
                    400,
                    "INVALID_BLEED_MM",
                    "bleedMm must be between "
                            + R54PreflightModels.MIN_BLEED_MM
                            + " and "
                            + R54PreflightModels.MAX_BLEED_MM,
                    false);
        }
        return bleedMm;
    }

    private static int requireMinImageDpi(Integer minImageDpi) {
        if (minImageDpi == null
                || minImageDpi < R54PreflightModels.MIN_IMAGE_DPI
                || minImageDpi > R54PreflightModels.MAX_IMAGE_DPI) {
            throw new PreflightApiException(
                    400,
                    "INVALID_MIN_IMAGE_DPI",
                    "minImageDpi must be between "
                            + R54PreflightModels.MIN_IMAGE_DPI
                            + " and "
                            + R54PreflightModels.MAX_IMAGE_DPI,
                    false);
        }
        return minImageDpi;
    }

    private static byte[] resolveKeyBytes(String configuredSecret) {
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
}
