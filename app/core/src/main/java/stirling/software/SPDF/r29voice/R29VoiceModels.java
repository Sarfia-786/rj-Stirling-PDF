package stirling.software.SPDF.r29voice;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models and API contracts for R43-F29 (R02 Multilingual TTS & R10 Voice Command
 * Mode).
 */
public final class R29VoiceModels {

    public static final String CLOUD_EVENT_SPEC_VERSION = "1.0";
    public static final String CLOUD_EVENT_TYPE =
            "com.signet.r43.r02_multilingual_tts_r10_voice_command_mode.v1";
    public static final String CLOUD_EVENT_SOURCE =
            "/api/v2/rj_stirling_pdf/r02-multilingual-tts-r10-voice-command-mode";

    private R29VoiceModels() {}

    public record CreateVoiceJobRequest(
            String textContent,
            String locale,
            String voiceId,
            Double speedRate,
            Boolean ssmlMode,
            String commandIntent) {}

    public record UpdateVoiceJobRequest(
            String textContent,
            String locale,
            String voiceId,
            Double speedRate,
            Boolean ssmlMode,
            String commandIntent,
            String status,
            Long expectedVersion) {}

    public record VoiceCommandRequest(String utterance, String locale) {}

    public record VoiceJobRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String textContent,
            String locale,
            String voiceId,
            double speedRate,
            boolean ssmlMode,
            String commandIntent,
            String audioSha256,
            long durationMs,
            String status,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record VoiceCommandResult(
            String utterance,
            String intent,
            double confidence,
            String locale,
            Map<String, String> parameters,
            List<String> matchedTokens,
            Instant evaluatedAt) {

        public VoiceCommandResult {
            parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
            matchedTokens = matchedTokens == null ? List.of() : List.copyOf(matchedTokens);
        }
    }

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String jobId,
            String principalId,
            String operation,
            String locale,
            int characterCount,
            long durationMs,
            String audioSha256,
            Instant recordedAt) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String subject,
            Instant time,
            String datacontenttype,
            String tenantid,
            String correlationid,
            Map<String, Object> data) {

        public CloudEventEnvelope {
            data = data == null ? Map.of() : Map.copyOf(data);
        }
    }

    public record CreateVoiceOutcome(
            VoiceJobRecord job, boolean replayed, CloudEventEnvelope event) {}
}
