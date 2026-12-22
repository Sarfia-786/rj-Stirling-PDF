/**
 * Typed client and contract for R43-F30 (R34 Neural OCR & R43 Attachment Ingestion).
 */

export const R30_OCR_PRIMARY_BASE_PATH =
  "/api/v2/rj_stirling_pdf/r34-neural-ocr-r43-attachment-ingestion";
export const R30_OCR_ALIAS_BASE_PATH = "/api/v2/rj_stirling_pdf/ocr-attachments";
export const R30_OCR_CLOUD_EVENT_TYPE =
  "com.signet.r43.r34_neural_ocr_r43_attachment_ingestion.v1";
export const R30_OCR_MAX_ATTACHMENT_BYTES = 26_214_400; // 25 MB

export const R30_OCR_ALLOWED_MIME_TYPES = [
  "application/pdf",
  "image/png",
  "image/jpeg",
  "image/tiff",
  "text/plain",
] as const;

export type R30OcrAllowedMimeType = (typeof R30_OCR_ALLOWED_MIME_TYPES)[number];

export type R30OcrJobStatus =
  | "QUEUED"
  | "PROCESSING"
  | "COMPLETED"
  | "QUARANTINED"
  | "FAILED"
  | "ARCHIVED";

export interface CreateOcrJobRequest {
  filename: string;
  mimeType: R30OcrAllowedMimeType | string;
  sizeBytes?: number;
  languageCode?: string;
  contentBase64?: string;
  rawText?: string;
  maxChunkChars?: number;
}

export interface UpdateOcrJobRequest {
  expectedVersion: number;
  status?: R30OcrJobStatus;
  languageCode?: string;
  extractedText?: string;
  quarantined?: boolean;
}

export interface OcrChunkRecord {
  id: string;
  jobId: string;
  tenantId: string;
  chunkIndex: number;
  content: string;
  tokenEstimate: number;
  charOffsetStart: number;
  charOffsetEnd: number;
  createdAt: string;
}

export interface OcrJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  filename: string;
  mimeType: string;
  sizeBytes: number;
  languageCode: string;
  extractedText: string;
  confidenceScore: number;
  attachmentSha256: string;
  quarantined: boolean;
  status: R30OcrJobStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
  chunks: OcrChunkRecord[];
}

export interface CreateOcrJobResponse {
  job: OcrJobRecord;
  replayed: boolean;
  correlationId: string;
}

export interface ListOcrJobsResponse {
  items: OcrJobRecord[];
  count: number;
  tenantId: string;
  correlationId: string;
}

export interface GetOcrJobResponse {
  job: OcrJobRecord;
  correlationId: string;
}

export interface DeleteOcrJobResponse {
  deleted: boolean;
  jobId: string;
  tenantId: string;
  correlationId: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  jobId: string;
  action: "CREATE" | "UPDATE" | "DELETE" | string;
  mimeType: string;
  sizeBytes: number;
  chunkCount: number;
  quarantined: boolean;
  actorId: string;
  recordedAt: string;
}

export interface OcrUsageResponse {
  tenantId: string;
  entries: UsageLedgerRecord[];
  count: number;
  totalBytes: number;
  quarantinedCount: number;
  correlationId: string;
}

export interface CloudEventEnvelope<TData = Record<string, unknown>> {
  specversion: "1.0";
  id: string;
  source: string;
  type: typeof R30_OCR_CLOUD_EVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: "application/json";
  data: TData;
}

export interface R30OcrApiError {
  code: string;
  message: string;
  retryable: boolean;
  degradedFallbackUsed: boolean;
  correlationId: string;
  timestamp: string;
}

export interface R30OcrClientOptions {
  baseUrl?: string;
  bearerToken?: string;
  apiKey?: string;
  tenantId?: string;
  fetchImpl?: typeof fetch;
}

export class R30OcrAdapterError extends Error {
  public readonly status: number;
  public readonly payload: R30OcrApiError | null;

  constructor(status: number, message: string, payload: R30OcrApiError | null) {
    super(message);
    this.name = "R30OcrAdapterError";
    this.status = status;
    this.payload = payload;
  }
}

export class R30OcrAttachmentIngestionAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly tenantId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R30OcrClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? R30_OCR_PRIMARY_BASE_PATH).replace(/\/+$/, "");
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.tenantId = options.tenantId;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  async createJob(
    request: CreateOcrJobRequest,
    idempotencyKey?: string,
  ): Promise<CreateOcrJobResponse> {
    this.assertClientPreflight(request);
    const headers = this.buildHeaders({
      "Content-Type": "application/json",
      ...(idempotencyKey ? { "Idempotency-Key": idempotencyKey } : {}),
    });
    return this.requestJson<CreateOcrJobResponse>(this.baseUrl, {
      method: "POST",
      headers,
      body: JSON.stringify(request),
    });
  }

  async listJobs(limit = 50): Promise<ListOcrJobsResponse> {
    const url = `${this.baseUrl}?limit=${encodeURIComponent(String(limit))}`;
    return this.requestJson<ListOcrJobsResponse>(url, {
      method: "GET",
      headers: this.buildHeaders(),
    });
  }

  async getJob(jobId: string): Promise<GetOcrJobResponse> {
    const url = `${this.baseUrl}/${encodeURIComponent(jobId)}`;
    return this.requestJson<GetOcrJobResponse>(url, {
      method: "GET",
      headers: this.buildHeaders(),
    });
  }

  async updateJob(jobId: string, request: UpdateOcrJobRequest): Promise<GetOcrJobResponse> {
    const url = `${this.baseUrl}/${encodeURIComponent(jobId)}`;
    return this.requestJson<GetOcrJobResponse>(url, {
      method: "PATCH",
      headers: this.buildHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify(request),
    });
  }

  async deleteJob(jobId: string): Promise<DeleteOcrJobResponse> {
    const url = `${this.baseUrl}/${encodeURIComponent(jobId)}`;
    return this.requestJson<DeleteOcrJobResponse>(url, {
      method: "DELETE",
      headers: this.buildHeaders(),
    });
  }

  async getUsage(limit = 200): Promise<OcrUsageResponse> {
    const url = `${this.baseUrl}/usage?limit=${encodeURIComponent(String(limit))}`;
    return this.requestJson<OcrUsageResponse>(url, {
      method: "GET",
      headers: this.buildHeaders(),
    });
  }

  getStreamUrl(): string {
    return `${this.baseUrl}/stream`;
  }

  private assertClientPreflight(request: CreateOcrJobRequest): void {
    if (!request.filename || request.filename.includes("..") || /[\\/]/.test(request.filename)) {
      throw new R30OcrAdapterError(
        400,
        "Filename must not contain path traversal or directory separator characters",
        null,
      );
    }
    if (
      request.sizeBytes !== undefined &&
      request.sizeBytes > R30_OCR_MAX_ATTACHMENT_BYTES
    ) {
      throw new R30OcrAdapterError(
        400,
        `Attachment exceeds max size of ${R30_OCR_MAX_ATTACHMENT_BYTES} bytes`,
        null,
      );
    }
  }

  private buildHeaders(extra: Record<string, string> = {}): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: "application/json",
      ...extra,
    };
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers["X-API-Key"] = this.apiKey;
    }
    if (this.tenantId) {
      headers["X-Tenant-Id"] = this.tenantId;
    }
    return headers;
  }

  private async requestJson<T>(url: string, init: RequestInit): Promise<T> {
    const response = await this.fetchImpl(url, init);
    const text = await response.text();
    const parsed = text ? (JSON.parse(text) as unknown) : null;
    if (!response.ok) {
      const apiErr = (parsed as R30OcrApiError | null) ?? null;
      throw new R30OcrAdapterError(
        response.status,
        apiErr?.message ?? `Request failed with status ${response.status}`,
        apiErr,
      );
    }
    return parsed as T;
  }
}
