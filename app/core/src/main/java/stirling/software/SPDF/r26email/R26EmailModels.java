package stirling.software.SPDF.r26email;

import java.time.Instant;
import java.util.Map;

public final class R26EmailModels {

    private R26EmailModels() {}

    public record CreateEmailRequest(
            String fromAddress,
            String toAddress,
            String subject,
            String templateKey,
            String bodyText,
            String direction) {}

    public record UpdateEmailStatusRequest(Long expectedVersion, String status) {}

    public record InboundReplyWebhookRequest(
            String messageId,
            String fromAddress,
            String bodyText,
            String timestampEpochSec,
            String signatureHex) {}

    public record EmailMessageRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String fromAddress,
            String toAddress,
            String subject,
            String templateKey,
            String bodyText,
            String messageSha256,
            String replySignatureHmac,
            String direction,
            String status,
            boolean degradedMode,
            String payloadSha256,
            long version,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record UsageLedgerRecord(
            String ledgerId,
            String tenantId,
            String messageId,
            String action,
            int units,
            String actor,
            Instant recordedAt) {}

    public record CreateEmailOutcome(EmailMessageRecord record, boolean replay) {}

    public record CloudEventEnvelope(
            String specversion,
            String id,
            String source,
            String type,
            String tenantid,
            String time,
            Map<String, Object> data) {}
}
