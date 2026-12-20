package stirling.software.SPDF.r24search;

import java.time.Instant;
import java.util.List;

/**
 * Immutable domain records and typed exception hierarchy for R43-F14 (R24 Hybrid Lexical-Vector
 * Search Adapter).
 */
public final class R24HybridSearchModels {

    private R24HybridSearchModels() {}

    public record QuantizedVector(String quantizedBase64, double min, double max, int dims) {
        public QuantizedVector {
            if (quantizedBase64 == null || quantizedBase64.isBlank()) {
                throw new IllegalArgumentException("quantizedBase64 must not be blank");
            }
            if (dims <= 0) {
                throw new IllegalArgumentException("dims must be positive");
            }
            if (!Double.isFinite(min) || !Double.isFinite(max) || max < min) {
                throw new IllegalArgumentException("vector min/max bounds are invalid");
            }
        }
    }

    public record SearchDocumentRecord(
            String id,
            String tenantId,
            String idempotencyKey,
            String documentId,
            String title,
            String contentText,
            String contentSha256,
            QuantizedVector quantizedVector,
            List<String> tags,
            long version,
            long checkpointSeq,
            String createdBy,
            Instant createdAt,
            Instant updatedAt) {
        public SearchDocumentRecord {
            tags = tags == null ? List.of() : List.copyOf(tags);
        }
    }

    public record IndexDocumentRequest(
            String tenantId,
            String documentId,
            String title,
            String contentText,
            List<Double> embedding,
            List<String> tags) {}

    public record UpdateDocumentRequest(
            String tenantId,
            String title,
            String contentText,
            List<Double> embedding,
            List<String> tags,
            Long expectedVersion) {}

    public record HybridQueryRequest(
            String tenantId,
            String queryText,
            List<Double> queryEmbedding,
            Integer topK,
            Integer rrfK,
            Double lexicalWeight,
            Double vectorWeight,
            List<String> requiredTags) {}

    public record SearchHit(
            String id,
            String documentId,
            String title,
            String snippet,
            List<String> tags,
            long version,
            long checkpointSeq,
            double bm25Score,
            Integer bm25Rank,
            double vectorScore,
            Integer vectorRank,
            double rrfScore) {
        public SearchHit {
            tags = tags == null ? List.of() : List.copyOf(tags);
        }
    }

    public record HybridSearchResponse(
            String tenantId,
            String queryText,
            int rrfK,
            boolean degradedFallbackUsed,
            String searchMode,
            long latencyMs,
            int totalCandidatesEvaluated,
            List<SearchHit> hits,
            String correlationId,
            Instant timestamp) {
        public HybridSearchResponse {
            hits = hits == null ? List.of() : List.copyOf(hits);
        }
    }

    public record UsageLedgerRecord(
            String id,
            String tenantId,
            String principalId,
            String operation,
            String documentId,
            String checkpointId,
            int resultCount,
            boolean degradedFallback,
            long latencyMs,
            String requestSha256,
            String correlationId,
            Instant recordedAt) {}

    public record IndexDocumentOutcome(SearchDocumentRecord document, boolean replayed) {}

    public record SyncCheckpointEvent(
            String eventType,
            String tenantId,
            String checkpointId,
            String documentId,
            long checkpointSeq,
            long version,
            String contentSha256,
            Instant timestamp) {}

    public static final class SearchValidationException extends RuntimeException {
        private final String errorCode;

        public SearchValidationException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class SearchNotFoundException extends RuntimeException {
        private final String errorCode;

        public SearchNotFoundException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class SearchConflictException extends RuntimeException {
        private final String errorCode;

        public SearchConflictException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }

    public static final class SearchRateLimitException extends RuntimeException {
        private final String errorCode;
        private final long retryAfterSeconds;

        public SearchRateLimitException(String errorCode, String message, long retryAfterSeconds) {
            super(message);
            this.errorCode = errorCode;
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public String getErrorCode() {
            return errorCode;
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
