package stirling.software.SPDF.r34ocr;

import java.time.Instant;
import java.util.List;

public final class R34OcrRedactionModels {

    private R34OcrRedactionModels() {}

    public record PiiRedactionFinding(
            String category, int pageNumber, int startOffset, int endOffset, String maskedToken) {}

    public record OcrRedactRequest(
            String pdfBase64,
            String rawTextFallback,
            List<String> categories,
            boolean permanentStreamScrub,
            int maxPagesPerChunk) {}

    public record SealRedactionRequest(long expectedVersion, String targetState, String reason) {}

    public record OcrAuditTransition(
            String id,
            String recordId,
            String tenantId,
            int seqNo,
            String transitionState,
            String prevChecksum,
            String entryChecksum,
            String eventType,
            Instant createdAt) {}

    public record OcrRedactionRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String payloadSha256,
            String state,
            long version,
            int pagesProcessed,
            int piiEntitiesRedacted,
            String redactedTextPreview,
            String redactedTextSha256,
            String outputHmac,
            String auditChecksum,
            boolean cacheHit,
            boolean degradedFallbackUsed,
            long latencyMs,
            List<PiiRedactionFinding> findings,
            Instant createdAt,
            Instant updatedAt,
            List<OcrAuditTransition> auditTrail) {}

    public record OcrTenantUsage(
            String tenantId,
            long totalJobs,
            long totalPagesProcessed,
            long totalPiiRedacted,
            long cacheHits,
            boolean degradedModeActive) {}
}
