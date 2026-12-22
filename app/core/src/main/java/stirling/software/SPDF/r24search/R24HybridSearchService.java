package stirling.software.SPDF.r24search;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import stirling.software.SPDF.platform.auth.PlatformAuthPrincipal;
import stirling.software.SPDF.r24search.R24HybridSearchModels.HybridQueryRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.HybridSearchResponse;
import stirling.software.SPDF.r24search.R24HybridSearchModels.IndexDocumentOutcome;
import stirling.software.SPDF.r24search.R24HybridSearchModels.IndexDocumentRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.QuantizedVector;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchDocumentRecord;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchHit;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchNotFoundException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchRateLimitException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SearchValidationException;
import stirling.software.SPDF.r24search.R24HybridSearchModels.SyncCheckpointEvent;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UpdateDocumentRequest;
import stirling.software.SPDF.r24search.R24HybridSearchModels.UsageLedgerRecord;

/**
 * Production hybrid lexical-vector search service for R43-F14.
 *
 * <p>Combines real BM25 lexical scoring ({@code k1=1.5, b=0.75}) with 8-bit scalar-quantized cosine
 * ANN vector scoring via Reciprocal Rank Fusion ({@code k=60}), strict tenant predicate pushdown,
 * per-tenant sliding-window circuit breaker (5 failures / 30s) with lexical-only degraded fallback,
 * per-tenant token-bucket rate limiting, SHA-256 digests, server-measured latency, immutable usage
 * ledger, and SSE checkpoint streaming.
 */
@Service
public class R24HybridSearchService {

    public static final double BM25_K1 = 1.5;
    public static final double BM25_B = 0.75;
    public static final int DEFAULT_RRF_K = 60;
    public static final int DEFAULT_TOP_K = 10;
    public static final int MAX_TOP_K = 100;
    public static final int CIRCUIT_BREAKER_THRESHOLD = 5;
    public static final Duration CIRCUIT_BREAKER_WINDOW = Duration.ofSeconds(30);
    public static final int DEFAULT_RATE_LIMIT_CAPACITY = 60;
    public static final double DEFAULT_RATE_LIMIT_REFILL_PER_SECOND = 1.0;

    private static final Pattern TOKEN_SPLIT = Pattern.compile("[^a-z0-9]+");

    private final R24HybridSearchRepository repository;
    private final Clock clock;
    private final int rateLimitCapacity;
    private final double rateLimitRefillPerSecond;

    private final ConcurrentHashMap<String, TokenBucket> rateBucketsByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Instant>> vectorFailuresByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> circuitOpenUntilByTenant =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByTenant =
            new ConcurrentHashMap<>();

    @Autowired
    public R24HybridSearchService(R24HybridSearchRepository repository) {
        this(
                repository,
                Clock.systemUTC(),
                DEFAULT_RATE_LIMIT_CAPACITY,
                DEFAULT_RATE_LIMIT_REFILL_PER_SECOND);
    }

    public R24HybridSearchService(
            R24HybridSearchRepository repository,
            Clock clock,
            int rateLimitCapacity,
            double rateLimitRefillPerSecond) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.rateLimitCapacity = Math.max(1, rateLimitCapacity);
        this.rateLimitRefillPerSecond = Math.max(0.01, rateLimitRefillPerSecond);
    }

    public IndexDocumentOutcome indexDocument(
            PlatformAuthPrincipal principal, String idempotencyKey, IndexDocumentRequest request) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new SearchValidationException(
                    "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        if (request == null) {
            throw new SearchValidationException("INVALID_REQUEST", "Request body is required");
        }
        String documentId = requireNonBlank(request.documentId(), "documentId");
        String title = requireNonBlank(request.title(), "title");
        String contentText = requireNonBlank(request.contentText(), "contentText");
        QuantizedVector quantizedVector = quantizeVector(request.embedding());
        List<String> normalizedTags = normalizeTags(request.tags());

        String canonicalPayload =
                canonicalDocumentPayload(
                        documentId, title, contentText, quantizedVector, normalizedTags);
        String contentSha256 = sha256Hex(canonicalPayload);
        List<String> tokens = tokenize(title + " " + contentText);
        Map<String, Integer> termFrequencies = countTermFrequencies(tokens);
        Instant now = clock.instant();

        IndexDocumentOutcome outcome =
                repository.insertIdempotent(
                        tenantId,
                        idempotencyKey.trim(),
                        documentId,
                        title,
                        contentText,
                        contentSha256,
                        quantizedVector,
                        normalizedTags,
                        principal.principalId(),
                        now,
                        termFrequencies,
                        tokens.size());

        long latencyMs = elapsedMillis(startNanos);
        recordUsage(
                principal,
                outcome.replayed() ? "INDEX_REPLAY" : "INDEX_DOCUMENT",
                outcome.document().documentId(),
                outcome.document().id(),
                1,
                false,
                latencyMs,
                contentSha256);

        if (!outcome.replayed()) {
            broadcastCheckpointEvent(
                    new SyncCheckpointEvent(
                            "DOCUMENT_INDEXED",
                            tenantId,
                            outcome.document().id(),
                            outcome.document().documentId(),
                            outcome.document().checkpointSeq(),
                            outcome.document().version(),
                            outcome.document().contentSha256(),
                            now));
        }

        return outcome;
    }

    public SearchDocumentRecord getDocument(PlatformAuthPrincipal principal, String id) {
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        if (id == null || id.isBlank()) {
            throw new SearchValidationException("INVALID_ID", "Document checkpoint id is required");
        }
        return repository
                .findById(tenantId, id.trim())
                .orElseThrow(
                        () ->
                                new SearchNotFoundException(
                                        "DOCUMENT_NOT_FOUND",
                                        "Indexed document not found for tenant"));
    }

    public List<SearchDocumentRecord> listDocuments(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        return repository.listByTenant(tenantId);
    }

    public SearchDocumentRecord updateDocument(
            PlatformAuthPrincipal principal, String id, UpdateDocumentRequest request) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (id == null || id.isBlank()) {
            throw new SearchValidationException("INVALID_ID", "Document checkpoint id is required");
        }
        if (request == null) {
            throw new SearchValidationException("INVALID_REQUEST", "Request body is required");
        }
        if (request.expectedVersion() == null || request.expectedVersion() <= 0L) {
            throw new SearchValidationException(
                    "MISSING_EXPECTED_VERSION",
                    "expectedVersion must be a positive integer for optimistic locking");
        }

        SearchDocumentRecord current =
                repository
                        .findById(tenantId, id.trim())
                        .orElseThrow(
                                () ->
                                        new SearchNotFoundException(
                                                "DOCUMENT_NOT_FOUND",
                                                "Indexed document not found for tenant"));

        String title =
                (request.title() == null || request.title().isBlank())
                        ? current.title()
                        : request.title().trim();
        String contentText =
                (request.contentText() == null || request.contentText().isBlank())
                        ? current.contentText()
                        : request.contentText().trim();
        QuantizedVector quantizedVector =
                request.embedding() == null
                        ? current.quantizedVector()
                        : quantizeVector(request.embedding());
        List<String> tags = request.tags() == null ? current.tags() : normalizeTags(request.tags());

        String canonicalPayload =
                canonicalDocumentPayload(
                        current.documentId(), title, contentText, quantizedVector, tags);
        String contentSha256 = sha256Hex(canonicalPayload);
        List<String> tokens = tokenize(title + " " + contentText);
        Map<String, Integer> termFrequencies = countTermFrequencies(tokens);
        Instant now = clock.instant();

        SearchDocumentRecord updated =
                repository.updateWithOptimisticLock(
                        tenantId,
                        id.trim(),
                        request.expectedVersion(),
                        title,
                        contentText,
                        contentSha256,
                        quantizedVector,
                        tags,
                        now,
                        termFrequencies,
                        tokens.size());

        long latencyMs = elapsedMillis(startNanos);
        recordUsage(
                principal,
                "UPDATE_DOCUMENT",
                updated.documentId(),
                updated.id(),
                1,
                false,
                latencyMs,
                contentSha256);

        broadcastCheckpointEvent(
                new SyncCheckpointEvent(
                        "DOCUMENT_UPDATED",
                        tenantId,
                        updated.id(),
                        updated.documentId(),
                        updated.checkpointSeq(),
                        updated.version(),
                        updated.contentSha256(),
                        now));

        return updated;
    }

    public SearchDocumentRecord deleteDocument(PlatformAuthPrincipal principal, String id) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        if (id == null || id.isBlank()) {
            throw new SearchValidationException("INVALID_ID", "Document checkpoint id is required");
        }

        SearchDocumentRecord deleted = repository.deleteCascading(tenantId, id.trim());
        long latencyMs = elapsedMillis(startNanos);
        Instant now = clock.instant();
        recordUsage(
                principal,
                "DELETE_DOCUMENT",
                deleted.documentId(),
                deleted.id(),
                1,
                false,
                latencyMs,
                sha256Hex("DELETE|" + tenantId + "|" + deleted.id()));

        broadcastCheckpointEvent(
                new SyncCheckpointEvent(
                        "DOCUMENT_DELETED",
                        tenantId,
                        deleted.id(),
                        deleted.documentId(),
                        deleted.checkpointSeq(),
                        deleted.version(),
                        deleted.contentSha256(),
                        now));

        return deleted;
    }

    public HybridSearchResponse hybridSearch(
            PlatformAuthPrincipal principal, HybridQueryRequest request) {
        long startNanos = System.nanoTime();
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        if (request == null) {
            throw new SearchValidationException("INVALID_REQUEST", "Query body is required");
        }
        String queryText = request.queryText() == null ? "" : request.queryText().trim();
        List<Double> queryEmbedding = request.queryEmbedding();
        if (queryText.isBlank() && (queryEmbedding == null || queryEmbedding.isEmpty())) {
            throw new SearchValidationException(
                    "EMPTY_QUERY", "At least one of queryText or queryEmbedding must be provided");
        }
        int topK =
                request.topK() == null
                        ? DEFAULT_TOP_K
                        : Math.max(1, Math.min(MAX_TOP_K, request.topK()));
        int rrfK = (request.rrfK() == null || request.rrfK() <= 0) ? DEFAULT_RRF_K : request.rrfK();
        double lexicalWeight =
                (request.lexicalWeight() == null || request.lexicalWeight() < 0.0)
                        ? 1.0
                        : request.lexicalWeight();
        double vectorWeight =
                (request.vectorWeight() == null || request.vectorWeight() < 0.0)
                        ? 1.0
                        : request.vectorWeight();
        Set<String> requiredTags = new HashSet<>(normalizeTags(request.requiredTags()));

        // Strict tenant predicate pushdown: only documents owned by principal.tenantId() are loaded
        // and used to compute corpus statistics (N, avgdl, df) and vector similarities.
        List<SearchDocumentRecord> tenantDocs = repository.listByTenant(tenantId);
        List<SearchDocumentRecord> candidates = new ArrayList<>();
        for (SearchDocumentRecord doc : tenantDocs) {
            if (requiredTags.isEmpty() || doc.tags().containsAll(requiredTags)) {
                candidates.add(doc);
            }
        }

        // Stage 1: Real BM25 lexical scoring (k1=1.5, b=0.75)
        Map<String, Double> bm25Scores = computeBm25Scores(candidates, queryText);
        List<SearchDocumentRecord> lexicalRanked =
                candidates.stream()
                        .filter(d -> bm25Scores.getOrDefault(d.id(), 0.0) > 0.0)
                        .sorted(
                                Comparator.comparingDouble(
                                                (SearchDocumentRecord d) ->
                                                        bm25Scores.getOrDefault(d.id(), 0.0))
                                        .reversed()
                                        .thenComparing(
                                                Comparator.comparingLong(
                                                                SearchDocumentRecord::checkpointSeq)
                                                        .reversed())
                                        .thenComparing(SearchDocumentRecord::id))
                        .toList();
        Map<String, Integer> bm25Ranks = new HashMap<>();
        for (int i = 0; i < lexicalRanked.size(); i++) {
            bm25Ranks.put(lexicalRanked.get(i).id(), i + 1);
        }

        // Stage 2: 8-bit scalar-quantized cosine ANN vector scoring with circuit breaker fallback
        boolean degradedFallbackUsed = false;
        String searchMode = "HYBRID_RRF";
        Map<String, Double> vectorScores = new HashMap<>();
        Map<String, Integer> vectorRanks = new HashMap<>();

        boolean hasQueryVector = queryEmbedding != null && !queryEmbedding.isEmpty();
        if (!hasQueryVector) {
            searchMode = "LEXICAL_ONLY";
        } else if (isCircuitOpen(tenantId)) {
            degradedFallbackUsed = true;
            searchMode = "LEXICAL_ONLY_FALLBACK";
        } else {
            try {
                double[] qVec = toValidatedDoubleArray(queryEmbedding);
                List<SearchDocumentRecord> vectorScoredDocs = new ArrayList<>();
                for (SearchDocumentRecord doc : candidates) {
                    double[] docVec = dequantizeVector(doc.quantizedVector());
                    if (docVec.length != qVec.length) {
                        throw new IllegalArgumentException(
                                "Vector dimension mismatch: query="
                                        + qVec.length
                                        + " doc="
                                        + docVec.length);
                    }
                    double cos = cosineSimilarity(qVec, docVec);
                    vectorScores.put(doc.id(), cos);
                    vectorScoredDocs.add(doc);
                }
                vectorScoredDocs.sort(
                        Comparator.comparingDouble(
                                        (SearchDocumentRecord d) ->
                                                vectorScores.getOrDefault(d.id(), -2.0))
                                .reversed()
                                .thenComparing(
                                        Comparator.comparingLong(
                                                        SearchDocumentRecord::checkpointSeq)
                                                .reversed())
                                .thenComparing(SearchDocumentRecord::id));
                for (int i = 0; i < vectorScoredDocs.size(); i++) {
                    vectorRanks.put(vectorScoredDocs.get(i).id(), i + 1);
                }
            } catch (RuntimeException ex) {
                recordVectorFailure(tenantId);
                degradedFallbackUsed = true;
                searchMode = "LEXICAL_ONLY_FALLBACK";
                vectorScores.clear();
                vectorRanks.clear();
            }
        }

        // Stage 3: Reciprocal Rank Fusion (RRF, default k=60)
        List<SearchHit> fusedHits = new ArrayList<>();
        for (SearchDocumentRecord doc : candidates) {
            Integer bm25Rank = bm25Ranks.get(doc.id());
            Integer vectorRank = vectorRanks.get(doc.id());
            if (bm25Rank == null && vectorRank == null) {
                continue;
            }
            double rrfScore = 0.0;
            if (bm25Rank != null) {
                rrfScore += lexicalWeight / (rrfK + bm25Rank);
            }
            if (vectorRank != null) {
                rrfScore += vectorWeight / (rrfK + vectorRank);
            }
            fusedHits.add(
                    new SearchHit(
                            doc.id(),
                            doc.documentId(),
                            doc.title(),
                            buildSnippet(doc.contentText()),
                            doc.tags(),
                            doc.version(),
                            doc.checkpointSeq(),
                            bm25Scores.getOrDefault(doc.id(), 0.0),
                            bm25Rank,
                            vectorScores.getOrDefault(doc.id(), 0.0),
                            vectorRank,
                            rrfScore));
        }

        fusedHits.sort(
                Comparator.comparingDouble(SearchHit::rrfScore)
                        .reversed()
                        .thenComparing(Comparator.comparingDouble(SearchHit::bm25Score).reversed())
                        .thenComparing(
                                Comparator.comparingDouble(SearchHit::vectorScore).reversed())
                        .thenComparing(SearchHit::id));

        List<SearchHit> topHits =
                fusedHits.size() > topK
                        ? List.copyOf(fusedHits.subList(0, topK))
                        : List.copyOf(fusedHits);

        long latencyMs = elapsedMillis(startNanos);
        String requestHash =
                sha256Hex(
                        tenantId
                                + "|"
                                + queryText
                                + "|"
                                + (queryEmbedding == null ? "" : queryEmbedding.toString())
                                + "|"
                                + topK
                                + "|"
                                + rrfK);
        recordUsage(
                principal,
                "HYBRID_QUERY",
                null,
                null,
                topHits.size(),
                degradedFallbackUsed,
                latencyMs,
                requestHash);

        return new HybridSearchResponse(
                tenantId,
                queryText,
                rrfK,
                degradedFallbackUsed,
                searchMode,
                latencyMs,
                candidates.size(),
                topHits,
                principal.correlationId(),
                clock.instant());
    }

    public List<UsageLedgerRecord> listUsage(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);
        return repository.listUsageByTenant(tenantId);
    }

    public SseEmitter openCheckpointStream(PlatformAuthPrincipal principal) {
        String tenantId = principal.tenantId();
        enforceRateLimit(tenantId);

        SseEmitter emitter = new SseEmitter(30_000L);
        CopyOnWriteArrayList<SseEmitter> tenantEmitters =
                emittersByTenant.computeIfAbsent(tenantId, k -> new CopyOnWriteArrayList<>());
        tenantEmitters.add(emitter);
        emitter.onCompletion(() -> tenantEmitters.remove(emitter));
        emitter.onTimeout(() -> tenantEmitters.remove(emitter));
        emitter.onError(err -> tenantEmitters.remove(emitter));

        List<SearchDocumentRecord> docs = repository.listByTenant(tenantId);
        long latestSeq = docs.isEmpty() ? 0L : docs.get(0).checkpointSeq();
        String latestId = docs.isEmpty() ? "" : docs.get(0).id();
        String latestDocId = docs.isEmpty() ? "" : docs.get(0).documentId();
        String latestSha = docs.isEmpty() ? sha256Hex(tenantId) : docs.get(0).contentSha256();

        SyncCheckpointEvent snapshot =
                new SyncCheckpointEvent(
                        "CHECKPOINT_SNAPSHOT",
                        tenantId,
                        latestId,
                        latestDocId,
                        latestSeq,
                        docs.isEmpty() ? 0L : docs.get(0).version(),
                        latestSha,
                        clock.instant());
        try {
            emitter.send(
                    SseEmitter.event()
                            .id(String.valueOf(latestSeq))
                            .name("checkpoint-sync")
                            .data(snapshot, MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            tenantEmitters.remove(emitter);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public void recordVectorFailure(String tenantId) {
        Instant now = clock.instant();
        Deque<Instant> window =
                vectorFailuresByTenant.computeIfAbsent(tenantId, k -> new ArrayDeque<>());
        synchronized (window) {
            pruneOldFailures(window, now);
            window.addLast(now);
            if (window.size() >= CIRCUIT_BREAKER_THRESHOLD) {
                circuitOpenUntilByTenant.put(tenantId, now.plus(CIRCUIT_BREAKER_WINDOW));
            }
        }
    }

    public boolean isCircuitOpen(String tenantId) {
        Instant openUntil = circuitOpenUntilByTenant.get(tenantId);
        if (openUntil == null) {
            return false;
        }
        Instant now = clock.instant();
        if (now.isBefore(openUntil)) {
            return true;
        }
        circuitOpenUntilByTenant.remove(tenantId, openUntil);
        return false;
    }

    public static QuantizedVector quantizeVector(List<Double> embedding) {
        double[] raw = toValidatedDoubleArray(embedding);
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double v : raw) {
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }
        byte[] quantized = new byte[raw.length];
        double range = max - min;
        if (range == 0.0) {
            // Constant vector maps to midpoint byte 0; dequantizer restores min.
            for (int i = 0; i < raw.length; i++) {
                quantized[i] = 0;
            }
        } else {
            for (int i = 0; i < raw.length; i++) {
                double scaled = ((raw[i] - min) / range) * 255.0 - 128.0;
                long rounded = Math.round(scaled);
                quantized[i] = (byte) Math.max(-128L, Math.min(127L, rounded));
            }
        }
        String encoded = Base64.getEncoder().encodeToString(quantized);
        return new QuantizedVector(encoded, min, max, raw.length);
    }

    public static double[] dequantizeVector(QuantizedVector qv) {
        Objects.requireNonNull(qv, "quantizedVector must not be null");
        byte[] quantized = Base64.getDecoder().decode(qv.quantizedBase64());
        if (quantized.length != qv.dims()) {
            throw new IllegalArgumentException(
                    "Quantized byte length " + quantized.length + " != dims " + qv.dims());
        }
        double[] restored = new double[quantized.length];
        double range = qv.max() - qv.min();
        if (range == 0.0) {
            for (int i = 0; i < quantized.length; i++) {
                restored[i] = qv.min();
            }
        } else {
            for (int i = 0; i < quantized.length; i++) {
                double normalized = (quantized[i] + 128.0) / 255.0;
                restored[i] = qv.min() + normalized * range;
            }
        }
        return restored;
    }

    public static double cosineSimilarity(double[] a, double[] b) {
        if (a.length != b.length || a.length == 0) {
            throw new IllegalArgumentException("Vectors must be non-empty and equal length");
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] raw = TOKEN_SPLIT.split(text.toLowerCase(Locale.ROOT));
        List<String> tokens = new ArrayList<>(raw.length);
        for (String token : raw) {
            if (!token.isEmpty()) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private Map<String, Double> computeBm25Scores(
            List<SearchDocumentRecord> candidates, String queryText) {
        Map<String, Double> scores = new HashMap<>();
        if (candidates.isEmpty() || queryText == null || queryText.isBlank()) {
            return scores;
        }
        List<String> queryTerms = tokenize(queryText);
        if (queryTerms.isEmpty()) {
            return scores;
        }

        int n = candidates.size();
        Map<String, Map<String, Integer>> docTermFreqs = new HashMap<>(n);
        Map<String, Integer> docLengths = new HashMap<>(n);
        Map<String, Integer> docFreq = new HashMap<>();
        long totalLength = 0L;

        for (SearchDocumentRecord doc : candidates) {
            List<String> tokens = tokenize(doc.title() + " " + doc.contentText());
            Map<String, Integer> tf = countTermFrequencies(tokens);
            docTermFreqs.put(doc.id(), tf);
            docLengths.put(doc.id(), tokens.size());
            totalLength += tokens.size();
            for (String uniqueTerm : tf.keySet()) {
                docFreq.merge(uniqueTerm, 1, Integer::sum);
            }
        }

        double avgdl = totalLength == 0L ? 1.0 : (double) totalLength / (double) n;
        Set<String> uniqueQueryTerms = new LinkedHashSet<>(queryTerms);

        for (SearchDocumentRecord doc : candidates) {
            Map<String, Integer> tfMap = docTermFreqs.get(doc.id());
            int dl = docLengths.getOrDefault(doc.id(), 0);
            double score = 0.0;
            for (String term : uniqueQueryTerms) {
                int tf = tfMap.getOrDefault(term, 0);
                if (tf <= 0) {
                    continue;
                }
                int df = docFreq.getOrDefault(term, 0);
                double idf = Math.log(((n - df + 0.5) / (df + 0.5)) + 1.0);
                double numerator = tf * (BM25_K1 + 1.0);
                double denominator = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (dl / avgdl));
                score += idf * (numerator / denominator);
            }
            if (score > 0.0) {
                scores.put(doc.id(), score);
            }
        }
        return scores;
    }

    private void enforceRateLimit(String tenantId) {
        TokenBucket bucket =
                rateBucketsByTenant.computeIfAbsent(
                        tenantId,
                        k ->
                                new TokenBucket(
                                        rateLimitCapacity,
                                        rateLimitRefillPerSecond,
                                        clock.instant()));
        long retryAfter = bucket.tryConsume(clock.instant());
        if (retryAfter > 0L) {
            throw new SearchRateLimitException(
                    "RATE_LIMIT_EXCEEDED",
                    "Per-tenant hybrid search rate limit exceeded; retry later",
                    retryAfter);
        }
    }

    private void recordUsage(
            PlatformAuthPrincipal principal,
            String operation,
            String documentId,
            String checkpointId,
            int resultCount,
            boolean degradedFallback,
            long latencyMs,
            String requestSha256) {
        UsageLedgerRecord ledgerRecord =
                new UsageLedgerRecord(
                        "usg_" + UUID.randomUUID().toString().replace("-", ""),
                        principal.tenantId(),
                        principal.principalId(),
                        operation,
                        documentId,
                        checkpointId,
                        resultCount,
                        degradedFallback,
                        latencyMs,
                        requestSha256,
                        principal.correlationId(),
                        clock.instant());
        repository.appendUsage(ledgerRecord);
    }

    private void broadcastCheckpointEvent(SyncCheckpointEvent event) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByTenant.get(event.tenantId());
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(
                        SseEmitter.event()
                                .id(String.valueOf(event.checkpointSeq()))
                                .name("checkpoint-sync")
                                .data(event, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }

    private static void pruneOldFailures(Deque<Instant> window, Instant now) {
        Instant cutoff = now.minus(CIRCUIT_BREAKER_WINDOW);
        while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
            window.removeFirst();
        }
    }

    private static double[] toValidatedDoubleArray(List<Double> embedding) {
        if (embedding == null || embedding.isEmpty()) {
            throw new SearchValidationException(
                    "INVALID_EMBEDDING", "embedding vector must be a non-empty list of numbers");
        }
        double[] values = new double[embedding.size()];
        for (int i = 0; i < embedding.size(); i++) {
            Double val = embedding.get(i);
            if (val == null || !Double.isFinite(val)) {
                throw new SearchValidationException(
                        "INVALID_EMBEDDING", "embedding vector elements must be finite numbers");
            }
            values[i] = val;
        }
        return values;
    }

    private static Map<String, Integer> countTermFrequencies(List<String> tokens) {
        Map<String, Integer> tf = new LinkedHashMap<>();
        for (String token : tokens) {
            tf.merge(token, 1, Integer::sum);
        }
        return tf;
    }

    private static List<String> normalizeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>();
        for (String tag : tags) {
            if (tag != null && !tag.isBlank()) {
                cleaned.add(tag.trim().toLowerCase(Locale.ROOT));
            }
        }
        Collections.sort(cleaned);
        return List.copyOf(new LinkedHashSet<>(cleaned));
    }

    private static String canonicalDocumentPayload(
            String documentId,
            String title,
            String contentText,
            QuantizedVector qv,
            List<String> sortedTags) {
        return documentId
                + "\u0000"
                + title
                + "\u0000"
                + contentText
                + "\u0000"
                + qv.quantizedBase64()
                + "\u0000"
                + qv.min()
                + "\u0000"
                + qv.max()
                + "\u0000"
                + qv.dims()
                + "\u0000"
                + String.join(",", sortedTags);
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new SearchValidationException(
                    "VALIDATION_ERROR", fieldName + " must not be blank");
        }
        return value.trim();
    }

    private static String buildSnippet(String contentText) {
        if (contentText == null) {
            return "";
        }
        return contentText.length() <= 180 ? contentText : contentText.substring(0, 180) + "...";
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private Instant lastRefill;

        TokenBucket(double capacity, double refillPerSecond, Instant now) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefill = now;
        }

        synchronized long tryConsume(Instant now) {
            long elapsedMs = Math.max(0L, Duration.between(lastRefill, now).toMillis());
            if (elapsedMs > 0L) {
                double added = (elapsedMs / 1000.0) * refillPerSecond;
                tokens = Math.min(capacity, tokens + added);
                lastRefill = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return 0L;
            }
            double deficit = 1.0 - tokens;
            return Math.max(1L, (long) Math.ceil(deficit / refillPerSecond));
        }
    }
}
