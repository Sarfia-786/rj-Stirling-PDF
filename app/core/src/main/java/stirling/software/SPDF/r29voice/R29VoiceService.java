package stirling.software.SPDF.r29voice;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r29voice.R29VoiceModels.CloudEventEnvelope;
import stirling.software.SPDF.r29voice.R29VoiceModels.CreateVoiceJobRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.CreateVoiceOutcome;
import stirling.software.SPDF.r29voice.R29VoiceModels.UpdateVoiceJobRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.UsageLedgerRecord;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceCommandRequest;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceCommandResult;
import stirling.software.SPDF.r29voice.R29VoiceModels.VoiceJobRecord;
import stirling.software.SPDF.r29voice.R29VoiceRepository.InsertResult;
import stirling.software.SPDF.r29voice.R29VoiceRepository.R29VoiceException;

/**
 * Core business service for R43-F29 (R02 Multilingual TTS & R10 Voice Command Mode): BCP-47 locale
 * validation, deterministic SHA-256 audio manifest hashing, voice command intent parsing,
 * per-tenant adaptive token-bucket rate limiting, CloudEvents 1.0 emission, and SSE fan-out.
 */
@Service
public class R29VoiceService {

    public static final double MIN_SPEED_RATE = 0.5;
    public static final double MAX_SPEED_RATE = 2.0;
    public static final int MAX_TEXT_LENGTH = 20_000;

    public static final String CODE_INVALID_LOCALE = "INVALID_LOCALE";
    public static final String CODE_INVALID_SPEED_RATE = "INVALID_SPEED_RATE";
    public static final String CODE_INVALID_TEXT_CONTENT = "INVALID_TEXT_CONTENT";
    public static final String CODE_INVALID_STATUS = "INVALID_STATUS";
    public static final String CODE_INVALID_COMMAND = "INVALID_COMMAND";
    public static final String CODE_MISSING_EXPECTED_VERSION = "MISSING_EXPECTED_VERSION";
    public static final String CODE_RATE_LIMIT_EXCEEDED = "RATE_LIMIT_EXCEEDED";

    public static final Set<String> SUPPORTED_LOCALES =
            Set.of("en-US", "en-GB", "es-ES", "fr-FR", "de-DE", "hi-IN", "pa-IN", "ja-JP", "ar-SA");

    private static final Map<String, String> DEFAULT_VOICE_BY_LOCALE =
            Map.of(
                    "en-US", "neural-en-us-aria",
                    "en-GB", "neural-en-gb-sonia",
                    "es-ES", "neural-es-es-elvira",
                    "fr-FR", "neural-fr-fr-denise",
                    "de-DE", "neural-de-de-katja",
                    "hi-IN", "neural-hi-in-swara",
                    "pa-IN", "neural-pa-in-gurpreet",
                    "ja-JP", "neural-ja-jp-nanami",
                    "ar-SA", "neural-ar-sa-zariyah");

    private static final Map<String, Double> CHARS_PER_SECOND_BY_LOCALE =
            Map.of(
                    "en-US", 15.0,
                    "en-GB", 14.5,
                    "es-ES", 16.0,
                    "fr-FR", 15.0,
                    "de-DE", 14.0,
                    "hi-IN", 13.5,
                    "pa-IN", 13.5,
                    "ja-JP", 7.5,
                    "ar-SA", 13.0);

    private static final Set<String> VALID_STATUSES =
            Set.of("READY", "SYNTHESIZING", "COMPLETED", "ARCHIVED", "FAILED");

    private static final Pattern SSML_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern PAGE_RANGE_PATTERN =
            Pattern.compile("\\bpages?\\s*(\\d+(?:\\s*-\\s*\\d+)?)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEGREES_PATTERN =
            Pattern.compile("\\b(90|180|270)\\s*(?:deg|degrees|°)?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PDFA_CONFORMANCE_PATTERN =
            Pattern.compile("\\bpdf/?a[-\\s]?([123][ab])\\b", Pattern.CASE_INSENSITIVE);

    private static final long SSE_TIMEOUT_MS = 300_000L;

    private final R29VoiceRepository repository;
    private final Clock clock;
    private final double bucketCapacity;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, TenantTokenBucket> bucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R29VoiceService(R29VoiceRepository repository) {
        this(repository, Clock.systemUTC(), 60.0, 1.0);
    }

    public R29VoiceService(
            R29VoiceRepository repository,
            Clock clock,
            double bucketCapacity,
            double refillTokensPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (bucketCapacity < 1.0) {
            throw new IllegalArgumentException("bucketCapacity must be >= 1.0");
        }
        if (refillTokensPerSecond < 0.0) {
            throw new IllegalArgumentException("refillTokensPerSecond must be >= 0.0");
        }
        this.bucketCapacity = bucketCapacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
    }

    public CreateVoiceOutcome createJob(
            PlatformAuthPrincipal principal,
            String idempotencyKeyHeader,
            CreateVoiceJobRequest request) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        if (request == null) {
            throw new R29VoiceException(
                    400, CODE_INVALID_TEXT_CONTENT, "Request body must not be null", false);
        }

        String textContent = validateTextContent(request.textContent());
        String locale = validateLocale(request.locale());
        double speedRate = validateSpeedRate(request.speedRate());
        boolean ssmlMode = Boolean.TRUE.equals(request.ssmlMode());
        String voiceId = resolveVoiceId(request.voiceId(), locale);
        String commandIntent = normalizeCommandIntent(request.commandIntent());

        String audioSha256 =
                computeAudioManifestSha256(locale, voiceId, speedRate, ssmlMode, textContent);
        long durationMs = estimateDurationMs(textContent, locale, speedRate, ssmlMode);
        String payloadSha256 =
                computePayloadSha256(
                        textContent, locale, voiceId, speedRate, ssmlMode, commandIntent);

        String effectiveIdemKey =
                (idempotencyKeyHeader == null || idempotencyKeyHeader.isBlank())
                        ? "auto-" + UUID.randomUUID()
                        : idempotencyKeyHeader.trim();

        Instant now = clock.instant();
        VoiceJobRecord candidate =
                new VoiceJobRecord(
                        "vtts_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        effectiveIdemKey,
                        textContent,
                        locale,
                        voiceId,
                        speedRate,
                        ssmlMode,
                        commandIntent,
                        audioSha256,
                        durationMs,
                        "READY",
                        payloadSha256,
                        1L,
                        principal.principalId(),
                        now,
                        now);

        InsertResult insertResult = repository.insertOrReplay(candidate);
        VoiceJobRecord persisted = insertResult.job();

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("action", insertResult.replayed() ? "JOB_REPLAYED" : "JOB_CREATED");
        eventData.put("jobId", persisted.id());
        eventData.put("locale", persisted.locale());
        eventData.put("voiceId", persisted.voiceId());
        eventData.put("speedRate", persisted.speedRate());
        eventData.put("audioSha256", persisted.audioSha256());
        eventData.put("durationMs", persisted.durationMs());
        eventData.put("version", persisted.version());

        CloudEventEnvelope envelope =
                buildCloudEvent(
                        principal.tenantId(),
                        principal.correlationId(),
                        "voice-job/" + persisted.id(),
                        eventData);

        if (!insertResult.replayed()) {
            repository.appendEvent(persisted.id(), envelope);
            repository.appendUsage(
                    new UsageLedgerRecord(
                            "vusg_" + UUID.randomUUID().toString().replace("-", ""),
                            principal.tenantId(),
                            persisted.id(),
                            principal.principalId(),
                            "TTS_SYNTHESIS",
                            persisted.locale(),
                            persisted.textContent().length(),
                            persisted.durationMs(),
                            persisted.audioSha256(),
                            now));
            publishSseEvent(principal.tenantId(), envelope);
        }

        return new CreateVoiceOutcome(persisted, insertResult.replayed(), envelope);
    }

    public List<VoiceJobRecord> listJobs(PlatformAuthPrincipal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        return repository.findAllByTenant(principal.tenantId());
    }

    public VoiceJobRecord getJob(PlatformAuthPrincipal principal, String id) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        return repository
                .findById(principal.tenantId(), id)
                .orElseThrow(
                        () ->
                                new R29VoiceException(
                                        404,
                                        R29VoiceRepository.CODE_NOT_FOUND,
                                        "Voice TTS job not found: " + id,
                                        false));
    }

    public VoiceJobRecord updateJob(
            PlatformAuthPrincipal principal, String id, UpdateVoiceJobRequest request) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 1) {
            throw new R29VoiceException(
                    400,
                    CODE_MISSING_EXPECTED_VERSION,
                    "expectedVersion (>= 1) is required for optimistic locking",
                    false);
        }

        VoiceJobRecord current =
                repository
                        .findById(principal.tenantId(), id)
                        .orElseThrow(
                                () ->
                                        new R29VoiceException(
                                                404,
                                                R29VoiceRepository.CODE_NOT_FOUND,
                                                "Voice TTS job not found: " + id,
                                                false));

        String nextText =
                request.textContent() != null
                        ? validateTextContent(request.textContent())
                        : current.textContent();
        String nextLocale =
                request.locale() != null ? validateLocale(request.locale()) : current.locale();
        double nextSpeed =
                request.speedRate() != null
                        ? validateSpeedRate(request.speedRate())
                        : current.speedRate();
        boolean nextSsml = request.ssmlMode() != null ? request.ssmlMode() : current.ssmlMode();
        String nextVoiceId =
                request.voiceId() != null
                        ? resolveVoiceId(request.voiceId(), nextLocale)
                        : current.voiceId();
        String nextIntent =
                request.commandIntent() != null
                        ? normalizeCommandIntent(request.commandIntent())
                        : current.commandIntent();
        String nextStatus =
                request.status() != null ? validateStatus(request.status()) : current.status();

        String nextAudioSha256 =
                computeAudioManifestSha256(nextLocale, nextVoiceId, nextSpeed, nextSsml, nextText);
        long nextDurationMs = estimateDurationMs(nextText, nextLocale, nextSpeed, nextSsml);
        String nextPayloadSha256 =
                computePayloadSha256(
                        nextText, nextLocale, nextVoiceId, nextSpeed, nextSsml, nextIntent);

        Instant now = clock.instant();
        VoiceJobRecord updatedCandidate =
                new VoiceJobRecord(
                        current.id(),
                        current.tenantId(),
                        current.idempotencyKey(),
                        nextText,
                        nextLocale,
                        nextVoiceId,
                        nextSpeed,
                        nextSsml,
                        nextIntent,
                        nextAudioSha256,
                        nextDurationMs,
                        nextStatus,
                        nextPayloadSha256,
                        request.expectedVersion() + 1L,
                        current.createdBy(),
                        current.createdAt(),
                        now);

        VoiceJobRecord saved =
                repository.updateWithOptimisticLock(updatedCandidate, request.expectedVersion());

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("action", "JOB_UPDATED");
        eventData.put("jobId", saved.id());
        eventData.put("locale", saved.locale());
        eventData.put("speedRate", saved.speedRate());
        eventData.put("audioSha256", saved.audioSha256());
        eventData.put("status", saved.status());
        eventData.put("version", saved.version());

        CloudEventEnvelope envelope =
                buildCloudEvent(
                        principal.tenantId(),
                        principal.correlationId(),
                        "voice-job/" + saved.id(),
                        eventData);
        repository.appendEvent(saved.id(), envelope);
        publishSseEvent(principal.tenantId(), envelope);
        return saved;
    }

    public boolean deleteJob(PlatformAuthPrincipal principal, String id) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        boolean deleted = repository.deleteByIdCascade(principal.tenantId(), id);
        if (!deleted) {
            throw new R29VoiceException(
                    404,
                    R29VoiceRepository.CODE_NOT_FOUND,
                    "Voice TTS job not found: " + id,
                    false);
        }
        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("action", "JOB_DELETED");
        eventData.put("jobId", id);
        CloudEventEnvelope envelope =
                buildCloudEvent(
                        principal.tenantId(),
                        principal.correlationId(),
                        "voice-job/" + id,
                        eventData);
        publishSseEvent(principal.tenantId(), envelope);
        return true;
    }

    public VoiceCommandResult executeVoiceCommand(
            PlatformAuthPrincipal principal, VoiceCommandRequest request) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        if (request == null || request.utterance() == null || request.utterance().isBlank()) {
            throw new R29VoiceException(
                    400, CODE_INVALID_COMMAND, "Voice command utterance must not be blank", false);
        }
        String locale =
                (request.locale() == null || request.locale().isBlank())
                        ? "en-US"
                        : validateLocale(request.locale());
        VoiceCommandResult result = parseVoiceCommand(request.utterance(), locale);

        Instant now = result.evaluatedAt();
        String commandHash =
                sha256Hex(
                        "cmd|" + locale + "|" + result.intent() + "|" + request.utterance().trim());
        repository.appendUsage(
                new UsageLedgerRecord(
                        "vusg_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        "cmd_" + commandHash.substring(0, 12),
                        principal.principalId(),
                        "VOICE_COMMAND:" + result.intent(),
                        locale,
                        request.utterance().trim().length(),
                        0L,
                        commandHash,
                        now));

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("action", "VOICE_COMMAND_PARSED");
        eventData.put("intent", result.intent());
        eventData.put("confidence", result.confidence());
        eventData.put("locale", locale);
        eventData.put("parameters", result.parameters());
        CloudEventEnvelope envelope =
                buildCloudEvent(
                        principal.tenantId(),
                        principal.correlationId(),
                        "voice-command/" + result.intent(),
                        eventData);
        publishSseEvent(principal.tenantId(), envelope);

        return result;
    }

    public VoiceCommandResult parseVoiceCommand(String utterance, String locale) {
        if (utterance == null || utterance.isBlank()) {
            throw new R29VoiceException(
                    400, CODE_INVALID_COMMAND, "Voice command utterance must not be blank", false);
        }
        String validatedLocale =
                (locale == null || locale.isBlank()) ? "en-US" : validateLocale(locale);
        String trimmed = utterance.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);

        IntentMatch best = evaluateIntents(lower, trimmed);
        return new VoiceCommandResult(
                trimmed,
                best.intent(),
                best.confidence(),
                validatedLocale,
                best.parameters(),
                best.matchedTokens(),
                clock.instant());
    }

    public List<UsageLedgerRecord> listUsage(PlatformAuthPrincipal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        return repository.findUsageByTenant(principal.tenantId());
    }

    public SseEmitter subscribe(PlatformAuthPrincipal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
        consumeRateLimitToken(principal.tenantId());
        String tenantId = principal.tenantId();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        CloudEventEnvelope welcome =
                buildCloudEvent(
                        tenantId,
                        principal.correlationId(),
                        "stream/connected",
                        Map.of("action", "STREAM_CONNECTED", "tenantId", tenantId));
        try {
            emitter.send(SseEmitter.event().id(welcome.id()).name(welcome.type()).data(welcome));
        } catch (IOException | IllegalStateException ignored) {
            list.remove(emitter);
        }
        return emitter;
    }

    public static String computeAudioManifestSha256(
            String locale, String voiceId, double speedRate, boolean ssmlMode, String textContent) {
        String canonical =
                "v1|audio-manifest|"
                        + locale
                        + "|"
                        + voiceId
                        + "|"
                        + String.format(Locale.ROOT, "%.3f", speedRate)
                        + "|"
                        + ssmlMode
                        + "|"
                        + textContent;
        return sha256Hex(canonical);
    }

    public static long estimateDurationMs(
            String textContent, String locale, double speedRate, boolean ssmlMode) {
        String spoken =
                ssmlMode
                        ? SSML_TAG_PATTERN.matcher(textContent).replaceAll(" ").trim()
                        : textContent.trim();
        int effectiveChars = Math.max(1, spoken.length());
        double baseCharsPerSecond = CHARS_PER_SECOND_BY_LOCALE.getOrDefault(locale, 15.0);
        double seconds = (effectiveChars / baseCharsPerSecond) / speedRate;
        return Math.max(250L, Math.round(seconds * 1000.0));
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String computePayloadSha256(
            String textContent,
            String locale,
            String voiceId,
            double speedRate,
            boolean ssmlMode,
            String commandIntent) {
        String canonical =
                "v1|payload|"
                        + locale
                        + "|"
                        + voiceId
                        + "|"
                        + String.format(Locale.ROOT, "%.3f", speedRate)
                        + "|"
                        + ssmlMode
                        + "|"
                        + commandIntent
                        + "|"
                        + textContent;
        return sha256Hex(canonical);
    }

    private static String validateTextContent(String textContent) {
        if (textContent == null || textContent.isBlank()) {
            throw new R29VoiceException(
                    400, CODE_INVALID_TEXT_CONTENT, "textContent must not be blank", false);
        }
        String trimmed = textContent.trim();
        if (trimmed.length() > MAX_TEXT_LENGTH) {
            throw new R29VoiceException(
                    400,
                    CODE_INVALID_TEXT_CONTENT,
                    "textContent exceeds maximum length of " + MAX_TEXT_LENGTH + " characters",
                    false);
        }
        return trimmed;
    }

    private static String validateLocale(String locale) {
        if (locale == null || locale.isBlank()) {
            throw new R29VoiceException(
                    400, CODE_INVALID_LOCALE, "locale must be a supported BCP-47 tag", false);
        }
        String trimmed = locale.trim();
        if (!SUPPORTED_LOCALES.contains(trimmed)) {
            throw new R29VoiceException(
                    400,
                    CODE_INVALID_LOCALE,
                    "Unsupported BCP-47 locale '"
                            + trimmed
                            + "'. Supported locales: "
                            + SUPPORTED_LOCALES,
                    false);
        }
        return trimmed;
    }

    private static double validateSpeedRate(Double speedRate) {
        double rate = speedRate == null ? 1.0 : speedRate;
        if (Double.isNaN(rate)
                || Double.isInfinite(rate)
                || rate < MIN_SPEED_RATE
                || rate > MAX_SPEED_RATE) {
            throw new R29VoiceException(
                    400,
                    CODE_INVALID_SPEED_RATE,
                    "speedRate must be between " + MIN_SPEED_RATE + " and " + MAX_SPEED_RATE,
                    false);
        }
        return Math.round(rate * 1000.0) / 1000.0;
    }

    private static String resolveVoiceId(String voiceId, String locale) {
        if (voiceId == null || voiceId.isBlank()) {
            return DEFAULT_VOICE_BY_LOCALE.getOrDefault(locale, "neural-en-us-aria");
        }
        return voiceId.trim();
    }

    private static String normalizeCommandIntent(String commandIntent) {
        if (commandIntent == null || commandIntent.isBlank()) {
            return "NONE";
        }
        return commandIntent.trim().toUpperCase(Locale.ROOT);
    }

    private static String validateStatus(String status) {
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(normalized)) {
            throw new R29VoiceException(
                    400,
                    CODE_INVALID_STATUS,
                    "Invalid status '" + status + "'. Allowed: " + VALID_STATUSES,
                    false);
        }
        return normalized;
    }

    private CloudEventEnvelope buildCloudEvent(
            String tenantId, String correlationId, String subject, Map<String, Object> data) {
        return new CloudEventEnvelope(
                R29VoiceModels.CLOUD_EVENT_SPEC_VERSION,
                UUID.randomUUID().toString(),
                R29VoiceModels.CLOUD_EVENT_SOURCE,
                R29VoiceModels.CLOUD_EVENT_TYPE,
                subject,
                clock.instant(),
                "application/json",
                tenantId,
                correlationId == null || correlationId.isBlank()
                        ? UUID.randomUUID().toString()
                        : correlationId,
                data);
    }

    private void publishSseEvent(String tenantId, CloudEventEnvelope envelope) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByTenant.get(tenantId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event().id(envelope.id()).name(envelope.type()).data(envelope));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private void consumeRateLimitToken(String tenantId) {
        TenantTokenBucket bucket =
                bucketsByTenant.computeIfAbsent(
                        tenantId,
                        k ->
                                new TenantTokenBucket(
                                        bucketCapacity,
                                        refillTokensPerSecond,
                                        clock.instant().toEpochMilli()));
        if (!bucket.tryConsume(clock.instant().toEpochMilli())) {
            throw new R29VoiceException(
                    429,
                    CODE_RATE_LIMIT_EXCEEDED,
                    "Per-tenant voice TTS rate limit exceeded; retry after backoff",
                    true);
        }
    }

    private record IntentMatch(
            String intent,
            double confidence,
            Map<String, String> parameters,
            List<String> matchedTokens) {}

    private static IntentMatch evaluateIntents(String lower, String original) {
        List<IntentMatch> candidates = new ArrayList<>();

        candidates.add(
                scoreIntent(
                        "MERGE_PDF",
                        lower,
                        List.of(
                                "merge",
                                "combine",
                                "join",
                                "stitch",
                                "concat",
                                "combinar",
                                "fusionner",
                                "zusammenführen",
                                "जोड़ें",
                                "ਮਿਲਾਓ"),
                        Map.of()));

        Map<String, String> splitParams = new LinkedHashMap<>();
        Matcher pageMatcher = PAGE_RANGE_PATTERN.matcher(original);
        if (pageMatcher.find()) {
            splitParams.put("pages", pageMatcher.group(1).replaceAll("\\s+", ""));
        }
        candidates.add(
                scoreIntent(
                        "SPLIT_PDF",
                        lower,
                        List.of(
                                "split",
                                "extract",
                                "separate",
                                "burst",
                                "slice",
                                "dividir",
                                "séparer",
                                "teilen",
                                "विभाजित",
                                "ਵੰਡੋ"),
                        splitParams));

        Map<String, String> rotateParams = new LinkedHashMap<>();
        Matcher degMatcher = DEGREES_PATTERN.matcher(original);
        if (degMatcher.find()) {
            rotateParams.put("degrees", degMatcher.group(1));
        } else {
            rotateParams.put("degrees", "90");
        }
        if (lower.contains("counterclockwise") || lower.contains("left")) {
            rotateParams.put("direction", "COUNTERCLOCKWISE");
        } else {
            rotateParams.put("direction", "CLOCKWISE");
        }
        candidates.add(
                scoreIntent(
                        "ROTATE_PAGE",
                        lower,
                        List.of(
                                "rotate", "turn", "flip", "orient", "rotar", "tourner", "drehen",
                                "घुमाएं", "ਘੁੰਮਾਓ"),
                        rotateParams));

        Map<String, String> redactParams = new LinkedHashMap<>();
        if (lower.contains("ssn") || lower.contains("social security")) {
            redactParams.put("target", "SSN");
        } else if (lower.contains("email")) {
            redactParams.put("target", "EMAIL");
        } else if (lower.contains("phone")) {
            redactParams.put("target", "PHONE");
        } else {
            redactParams.put("target", "ALL_PII");
        }
        candidates.add(
                scoreIntent(
                        "REDACT_PII",
                        lower,
                        List.of(
                                "redact",
                                "pii",
                                "mask",
                                "censor",
                                "anonymize",
                                "sanitize",
                                "blackout",
                                "censurar",
                                "masquer",
                                "schwärzen"),
                        redactParams));

        Map<String, String> pdfaParams = new LinkedHashMap<>();
        Matcher pdfaMatcher = PDFA_CONFORMANCE_PATTERN.matcher(original);
        if (pdfaMatcher.find()) {
            pdfaParams.put("conformance", "PDF/A-" + pdfaMatcher.group(1).toLowerCase(Locale.ROOT));
        } else {
            pdfaParams.put("conformance", "PDF/A-2b");
        }
        candidates.add(
                scoreIntent(
                        "EXPORT_PDFA",
                        lower,
                        List.of(
                                "pdf/a",
                                "pdfa",
                                "pdf-a",
                                "archival",
                                "archive",
                                "iso 19005",
                                "long-term"),
                        pdfaParams));

        IntentMatch best = null;
        for (IntentMatch candidate : candidates) {
            if (candidate.matchedTokens().isEmpty()) {
                continue;
            }
            if (best == null || candidate.confidence() > best.confidence()) {
                best = candidate;
            }
        }
        if (best == null) {
            return new IntentMatch("UNKNOWN", 0.15, Map.of(), List.of());
        }
        return best;
    }

    private static IntentMatch scoreIntent(
            String intent,
            String lowerUtterance,
            List<String> keywords,
            Map<String, String> params) {
        List<String> matched = new ArrayList<>();
        for (String kw : keywords) {
            if (lowerUtterance.contains(kw)) {
                matched.add(kw);
            }
        }
        if (matched.isEmpty()) {
            return new IntentMatch(intent, 0.0, Map.of(), List.of());
        }
        boolean pdfContext =
                lowerUtterance.contains("pdf")
                        || lowerUtterance.contains("page")
                        || lowerUtterance.contains("document")
                        || lowerUtterance.contains("file");
        double base = 0.78 + Math.min(0.16, (matched.size() - 1) * 0.08);
        double bonus = pdfContext ? 0.05 : 0.0;
        double confidence = Math.min(0.99, Math.round((base + bonus) * 100.0) / 100.0);
        return new IntentMatch(intent, confidence, params, matched);
    }

    private static final class TenantTokenBucket {

        private final double baseCapacity;
        private final double baseRefillPerSecond;
        private double tokens;
        private long lastRefillEpochMs;
        private int consecutiveRejections;

        private TenantTokenBucket(
                double baseCapacity, double baseRefillPerSecond, long nowEpochMs) {
            this.baseCapacity = baseCapacity;
            this.baseRefillPerSecond = baseRefillPerSecond;
            this.tokens = baseCapacity;
            this.lastRefillEpochMs = nowEpochMs;
            this.consecutiveRejections = 0;
        }

        private synchronized boolean tryConsume(long nowEpochMs) {
            long elapsedMs = Math.max(0L, nowEpochMs - lastRefillEpochMs);
            if (elapsedMs > 0L && baseRefillPerSecond > 0.0) {
                double adaptiveFactor = 1.0 / (1.0 + (consecutiveRejections * 0.25));
                double added = (elapsedMs / 1000.0) * baseRefillPerSecond * adaptiveFactor;
                tokens = Math.min(baseCapacity, tokens + added);
                lastRefillEpochMs = nowEpochMs;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                consecutiveRejections = 0;
                return true;
            }
            consecutiveRejections = Math.min(12, consecutiveRejections + 1);
            return false;
        }
    }
}
