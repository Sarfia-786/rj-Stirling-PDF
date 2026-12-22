/**
 * R43-F24: R01 Deterministic PDF & Branded Report Export
 * Typed TypeScript client and contract adapter.
 */

export const R24_EXPORT_PRIMARY_PATH =
  '/api/v2/rj_stirling_pdf/r01-deterministic-pdf-branded-report-export';
export const R24_EXPORT_ALIAS_PATH = '/api/v2/rj_stirling_pdf/document-exports';
export const R24_CLOUDEVENT_TYPE =
  'com.signet.r43.r01_deterministic_pdf_branded_report_export.v1';

export type ExportFormat = 'PDF_A3B' | 'PDF_A2B' | 'BRANDED_PDF';

export type ExportJobStatus = 'QUEUED' | 'RENDERING' | 'COMPLETED' | 'FAILED';

export interface CreateExportJobRequest {
  idempotencyKey: string;
  templateName: string;
  exportFormat: ExportFormat;
  brandProfile: string;
  pdfaProfile?: string;
  astPayload: Record<string, unknown>;
  pageCount?: number;
}

export interface UpdateExportStatusRequest {
  jobStatus: ExportJobStatus;
  expectedVersion: number;
  pageCount?: number;
  renderLatencyMs?: number;
  degradedMode?: boolean;
  failureReason?: string;
}

export interface ExportJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  templateName: string;
  exportFormat: ExportFormat;
  brandProfile: string;
  astJson: string;
  renderedHtml: string | null;
  renderedHtmlSha256: string;
  pdfaProfile: string;
  jobStatus: ExportJobStatus;
  pageCount: number;
  renderLatencyMs: number;
  degradedMode: boolean;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  jobId: string;
  operationType: string;
  exportFormat: ExportFormat;
  pageCount: number;
  renderLatencyMs: number;
  degradedMode: boolean;
  actorId: string;
  recordedAt: string;
}

export interface CloudEventEnvelope<TData = Record<string, unknown>> {
  specversion: '1.0';
  id: string;
  source: string;
  type: typeof R24_CLOUDEVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: 'application/json';
  data: TData;
}

export interface ExportApiErrorBody {
  error: string;
  message: string;
  status: number;
}

export class R24ExportApiError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = 'R24ExportApiError';
    this.status = status;
    this.code = code;
  }
}

export interface R24ExportClientOptions {
  baseUrl?: string;
  endpointPath?: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export interface CreateExportJobResponse {
  job: ExportJobRecord;
  replayed: boolean;
  status: number;
}

export class R24DeterministicPdfExportClient {
  private readonly baseUrl: string;
  private readonly endpointPath: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R24ExportClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    this.endpointPath = options.endpointPath ?? R24_EXPORT_PRIMARY_PATH;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      ...extra,
    };
    if (this.bearerToken) {
      headers['Authorization'] = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    return headers;
  }

  private url(suffix = ''): string {
    return `${this.baseUrl}${this.endpointPath}${suffix}`;
  }

  private async parseError(response: Response): Promise<R24ExportApiError> {
    try {
      const body = (await response.json()) as Partial<ExportApiErrorBody>;
      return new R24ExportApiError(
        response.status,
        body.error ?? 'EXPORT_API_ERROR',
        body.message ?? response.statusText,
      );
    } catch {
      return new R24ExportApiError(
        response.status,
        'EXPORT_API_ERROR',
        response.statusText || `HTTP ${response.status}`,
      );
    }
  }

  async createJob(request: CreateExportJobRequest): Promise<CreateExportJobResponse> {
    const response = await this.fetchImpl(this.url(), {
      method: 'POST',
      headers: this.buildHeaders({
        'Content-Type': 'application/json',
        'Idempotency-Key': request.idempotencyKey,
      }),
      body: JSON.stringify(request),
    });
    if (!response.ok) {
      throw await this.parseError(response);
    }
    const job = (await response.json()) as ExportJobRecord;
    const replayed =
      response.status === 200 || response.headers.get('X-Idempotent-Replay') === 'true';
    return { job, replayed, status: response.status };
  }

  async listJobs(): Promise<ExportJobRecord[]> {
    const response = await this.fetchImpl(this.url(), {
      method: 'GET',
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      throw await this.parseError(response);
    }
    return (await response.json()) as ExportJobRecord[];
  }

  async getJob(id: string): Promise<ExportJobRecord> {
    const response = await this.fetchImpl(this.url(`/${encodeURIComponent(id)}`), {
      method: 'GET',
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      throw await this.parseError(response);
    }
    return (await response.json()) as ExportJobRecord;
  }

  async updateStatus(id: string, request: UpdateExportStatusRequest): Promise<ExportJobRecord> {
    const response = await this.fetchImpl(this.url(`/${encodeURIComponent(id)}/status`), {
      method: 'PATCH',
      headers: this.buildHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(request),
    });
    if (!response.ok) {
      throw await this.parseError(response);
    }
    return (await response.json()) as ExportJobRecord;
  }

  async deleteJob(id: string): Promise<void> {
    const response = await this.fetchImpl(this.url(`/${encodeURIComponent(id)}`), {
      method: 'DELETE',
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      throw await this.parseError(response);
    }
  }

  async listUsage(): Promise<UsageLedgerRecord[]> {
    const response = await this.fetchImpl(this.url('/usage'), {
      method: 'GET',
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      throw await this.parseError(response);
    }
    return (await response.json()) as UsageLedgerRecord[];
  }

  buildStreamUrl(): string {
    return this.url('/stream');
  }
}
