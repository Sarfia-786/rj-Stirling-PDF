/**
 * R43-F14: Typed TypeScript adapter and Reciprocal Rank Fusion (RRF) contract for the
 * R24 Hybrid Lexical-Vector Search Adapter.
 *
 * Matches the exact Spring Boot REST & SSE routes:
 *  - /api/v2/rj_stirling_pdf/r24-hybrid-lexical-vector-search-adapter
 *  - /api/v2/rj_stirling_pdf/hybrid-search
 */

export const R24_HYBRID_SEARCH_PRIMARY_BASE_PATH =
  "/api/v2/rj_stirling_pdf/r24-hybrid-lexical-vector-search-adapter" as const;

export const R24_HYBRID_SEARCH_ALIAS_BASE_PATH =
  "/api/v2/rj_stirling_pdf/hybrid-search" as const;

export const R24_DEFAULT_RRF_K = 60 as const;
export const R24_BM25_K1 = 1.5 as const;
export const R24_BM25_B = 0.75 as const;

export type SearchMode = "HYBRID_RRF" | "LEXICAL_ONLY" | "LEXICAL_ONLY_FALLBACK";

export interface QuantizedVector {
  readonly quantizedBase64: string;
  readonly min: number;
  readonly max: number;
  readonly dims: number;
}

export interface SearchDocumentRecord {
  readonly id: string;
  readonly tenantId: string;
  readonly idempotencyKey: string;
  readonly documentId: string;
  readonly title: string;
  readonly contentText: string;
  readonly contentSha256: string;
  readonly quantizedVector: QuantizedVector;
  readonly tags: readonly string[];
  readonly version: number;
  readonly checkpointSeq: number;
  readonly createdBy: string;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface IndexDocumentRequest {
  readonly tenantId?: string;
  readonly documentId: string;
  readonly title: string;
  readonly contentText: string;
  readonly embedding: readonly number[];
  readonly tags?: readonly string[];
}

export interface UpdateDocumentRequest {
  readonly tenantId?: string;
  readonly title?: string;
  readonly contentText?: string;
  readonly embedding?: readonly number[];
  readonly tags?: readonly string[];
  readonly expectedVersion: number;
}

export interface HybridQueryRequest {
  readonly tenantId?: string;
  readonly queryText?: string;
  readonly queryEmbedding?: readonly number[];
  readonly topK?: number;
  readonly rrfK?: number;
  readonly lexicalWeight?: number;
  readonly vectorWeight?: number;
  readonly requiredTags?: readonly string[];
}

export interface SearchHit {
  readonly id: string;
  readonly documentId: string;
  readonly title: string;
  readonly snippet: string;
  readonly tags: readonly string[];
  readonly version: number;
  readonly checkpointSeq: number;
  readonly bm25Score: number;
  readonly bm25Rank: number | null;
  readonly vectorScore: number;
  readonly vectorRank: number | null;
  readonly rrfScore: number;
}

export interface HybridSearchResponse {
  readonly tenantId: string;
  readonly queryText: string;
  readonly rrfK: number;
  readonly degradedFallbackUsed: boolean;
  readonly searchMode: SearchMode;
  readonly latencyMs: number;
  readonly totalCandidatesEvaluated: number;
  readonly hits: readonly SearchHit[];
  readonly correlationId: string;
  readonly timestamp: string;
}

export interface DocumentListResponse {
  readonly tenantId: string;
  readonly count: number;
  readonly documents: readonly SearchDocumentRecord[];
  readonly correlationId: string;
}

export interface DeleteDocumentResponse {
  readonly deleted: boolean;
  readonly id: string;
  readonly documentId: string;
  readonly tenantId: string;
  readonly correlationId: string;
  readonly timestamp: string;
}

export interface UsageLedgerRecord {
  readonly id: string;
  readonly tenantId: string;
  readonly principalId: string;
  readonly operation: string;
  readonly documentId: string | null;
  readonly checkpointId: string | null;
  readonly resultCount: number;
  readonly degradedFallback: boolean;
  readonly latencyMs: number;
  readonly requestSha256: string;
  readonly correlationId: string;
  readonly recordedAt: string;
}

export interface UsageLedgerResponse {
  readonly tenantId: string;
  readonly count: number;
  readonly entries: readonly UsageLedgerRecord[];
  readonly correlationId: string;
}

export interface SyncCheckpointEvent {
  readonly eventType:
    | "CHECKPOINT_SNAPSHOT"
    | "DOCUMENT_INDEXED"
    | "DOCUMENT_UPDATED"
    | "DOCUMENT_DELETED";
  readonly tenantId: string;
  readonly checkpointId: string;
  readonly documentId: string;
  readonly checkpointSeq: number;
  readonly version: number;
  readonly contentSha256: string;
  readonly timestamp: string;
}

export interface ApiErrorEnvelope {
  readonly code: string;
  readonly message: string;
  readonly retryable: boolean;
  readonly degradedFallbackUsed: boolean;
  readonly correlationId: string;
  readonly timestamp: string;
  readonly retryAfterSeconds?: number;
}

export class R24HybridSearchApiError extends Error {
  readonly status: number;
  readonly envelope: ApiErrorEnvelope;

  constructor(status: number, envelope: ApiErrorEnvelope) {
    super(`${envelope.code}: ${envelope.message}`);
    this.name = "R24HybridSearchApiError";
    this.status = status;
    this.envelope = envelope;
  }
}

/**
 * Computes Reciprocal Rank Fusion (RRF) score matching the backend contract (default k=60).
 */
export function computeRrfScore(
  bm25Rank: number | null,
  vectorRank: number | null,
  rrfK: number = R24_DEFAULT_RRF_K,
  lexicalWeight: number = 1.0,
  vectorWeight: number = 1.0
): number {
  let score = 0;
  if (bm25Rank !== null && bm25Rank > 0) {
    score += lexicalWeight / (rrfK + bm25Rank);
  }
  if (vectorRank !== null && vectorRank > 0) {
    score += vectorWeight / (rrfK + vectorRank);
  }
  return score;
}

/**
 * Quantizes a floating-point vector into signed 8-bit integers [-128, 127] with (min, max) bounds.
 */
export function quantizeVector8Bit(embedding: readonly number[]): QuantizedVector {
  if (embedding.length === 0) {
    throw new Error("embedding must not be empty");
  }
  let min = Number.POSITIVE_INFINITY;
  let max = Number.NEGATIVE_INFINITY;
  for (const val of embedding) {
    if (!Number.isFinite(val)) {
      throw new Error("embedding elements must be finite numbers");
    }
    if (val < min) min = val;
    if (val > max) max = val;
  }

  const bytes = new Uint8Array(embedding.length);
  const range = max - min;
  if (range === 0) {
    bytes.fill(0);
  } else {
    for (let i = 0; i < embedding.length; i++) {
      const scaled = ((embedding[i] - min) / range) * 255 - 128;
      const clamped = Math.max(-128, Math.min(127, Math.round(scaled)));
      bytes[i] = clamped & 0xff;
    }
  }

  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  const quantizedBase64 =
    typeof btoa === "function"
      ? btoa(binary)
      : Buffer.from(bytes).toString("base64");

  return { quantizedBase64, min, max, dims: embedding.length };
}

/**
 * Dequantizes an 8-bit scalar-quantized vector back into floating-point coordinates.
 */
export function dequantizeVector8Bit(qv: QuantizedVector): number[] {
  const bytes =
    typeof atob === "function"
      ? Uint8Array.from(atob(qv.quantizedBase64), (ch) => ch.charCodeAt(0))
      : new Uint8Array(Buffer.from(qv.quantizedBase64, "base64"));

  if (bytes.length !== qv.dims) {
    throw new Error(`Quantized byte length ${bytes.length} != dims ${qv.dims}`);
  }
  const range = qv.max - qv.min;
  const restored = new Array<number>(bytes.length);
  if (range === 0) {
    restored.fill(qv.min);
  } else {
    for (let i = 0; i < bytes.length; i++) {
      const signed = bytes[i] > 127 ? bytes[i] - 256 : bytes[i];
      restored[i] = qv.min + ((signed + 128) / 255) * range;
    }
  }
  return restored;
}

export interface R24ClientOptions {
  readonly baseUrl?: string;
  readonly routePrefix?:
    | typeof R24_HYBRID_SEARCH_PRIMARY_BASE_PATH
    | typeof R24_HYBRID_SEARCH_ALIAS_BASE_PATH;
  readonly bearerToken: string;
  readonly tenantId?: string;
  readonly fetchImpl?: typeof fetch;
}

export class R24HybridSearchAdapterClient {
  private readonly baseUrl: string;
  private readonly routePrefix: string;
  private readonly bearerToken: string;
  private readonly tenantId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R24ClientOptions) {
    this.baseUrl = (options.baseUrl ?? "").replace(/\/+$/, "");
    this.routePrefix = options.routePrefix ?? R24_HYBRID_SEARCH_PRIMARY_BASE_PATH;
    this.bearerToken = options.bearerToken;
    this.tenantId = options.tenantId;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  async indexDocument(
    idempotencyKey: string,
    payload: IndexDocumentRequest
  ): Promise<{ document: SearchDocumentRecord; replayed: boolean }> {
    const res = await this.fetchImpl(this.url("/documents"), {
      method: "POST",
      headers: this.headers({ "Idempotency-Key": idempotencyKey }),
      body: JSON.stringify(payload),
    });
    const document = await this.parseJson<SearchDocumentRecord>(res);
    return {
      document,
      replayed: res.headers.get("X-Idempotency-Replay") === "true" || res.status === 200,
    };
  }

  async listDocuments(): Promise<DocumentListResponse> {
    const res = await this.fetchImpl(this.url("/documents"), {
      method: "GET",
      headers: this.headers(),
    });
    return this.parseJson<DocumentListResponse>(res);
  }

  async getDocument(id: string): Promise<SearchDocumentRecord> {
    const res = await this.fetchImpl(this.url(`/documents/${encodeURIComponent(id)}`), {
      method: "GET",
      headers: this.headers(),
    });
    return this.parseJson<SearchDocumentRecord>(res);
  }

  async updateDocument(
    id: string,
    payload: UpdateDocumentRequest
  ): Promise<SearchDocumentRecord> {
    const res = await this.fetchImpl(this.url(`/documents/${encodeURIComponent(id)}`), {
      method: "PATCH",
      headers: this.headers(),
      body: JSON.stringify(payload),
    });
    return this.parseJson<SearchDocumentRecord>(res);
  }

  async deleteDocument(id: string): Promise<DeleteDocumentResponse> {
    const res = await this.fetchImpl(this.url(`/documents/${encodeURIComponent(id)}`), {
      method: "DELETE",
      headers: this.headers(),
    });
    return this.parseJson<DeleteDocumentResponse>(res);
  }

  async hybridQuery(payload: HybridQueryRequest): Promise<HybridSearchResponse> {
    const res = await this.fetchImpl(this.url("/query"), {
      method: "POST",
      headers: this.headers(),
      body: JSON.stringify(payload),
    });
    return this.parseJson<HybridSearchResponse>(res);
  }

  async listUsage(): Promise<UsageLedgerResponse> {
    const res = await this.fetchImpl(this.url("/usage"), {
      method: "GET",
      headers: this.headers(),
    });
    return this.parseJson<UsageLedgerResponse>(res);
  }

  getStreamUrl(): string {
    return this.url("/stream");
  }

  private url(path: string): string {
    return `${this.baseUrl}${this.routePrefix}${path}`;
  }

  private headers(extra?: Record<string, string>): Record<string, string> {
    const hdrs: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      "Content-Type": "application/json",
      Accept: "application/json",
      ...(extra ?? {}),
    };
    if (this.tenantId) {
      hdrs["X-Tenant-Id"] = this.tenantId;
    }
    return hdrs;
  }

  private async parseJson<T>(res: Response): Promise<T> {
    const body = (await res.json()) as T | ApiErrorEnvelope;
    if (!res.ok) {
      throw new R24HybridSearchApiError(res.status, body as ApiErrorEnvelope);
    }
    return body as T;
  }
}
