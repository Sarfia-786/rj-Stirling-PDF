/**
 * Production TypeScript adapter for R43-F44 (R34 Neural PII-to-Redaction Bridge).
 */

export const R44_PRIMARY_BASE_PATH =
  '/api/v2/rj_stirling_pdf/r34-neural-pii-to-redaction-bridge';
export const R44_ALIAS_BASE_PATH =
  '/api/v2/rj_stirling_pdf/pii-redaction-bridge';

export type R44DetectorProfile =
  | 'HIPAA_SAFE_HARBOR'
  | 'GDPR_PII'
  | 'PCI_DSS'
  | 'CUSTOM';

export type R44BridgeStatus = 'ACTIVE' | 'PAUSED' | 'COMPLETED';

export interface R44CreateBridgeRequest {
  sourceOcrJobId: string;
  detectorProfile: R44DetectorProfile;
  confidenceThresholdPct: number;
  entityTypes: string[];
  autoRasterize?: boolean;
  idempotencyKey?: string;
}

export interface R44UpdateBridgeRequest {
  detectorProfile?: R44DetectorProfile;
  confidenceThresholdPct?: number;
  entityTypes?: string[];
  autoRasterize?: boolean;
  status?: R44BridgeStatus;
  expectedVersion?: number;
}

export interface R44BridgeRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  sourceOcrJobId: string;
  detectorProfile: R44DetectorProfile;
  confidenceThresholdPct: number;
  entityTypes: string[];
  autoRasterize: boolean;
  auditHmac: string;
  status: R44BridgeStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface R44UsageLedgerEntry {
  id: string;
  tenantId: string;
  bridgeId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  confidenceThresholdPct: number | null;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface R44ApiError {
  code: string;
  message: string;
  retryable: boolean;
  degradedFallbackUsed: boolean;
  correlationId: string;
  timestamp: string;
}

export interface R44ClientOptions {
  baseUrl?: string;
  basePath?: string;
  tenantId: string;
  accessToken: string;
  fetchImpl?: typeof fetch;
}

export class R44PiiBridgeClientError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly retryable: boolean;
  public readonly correlationId?: string;

  constructor(status: number, body: Partial<R44ApiError>, fallbackMessage: string) {
    super(body.message || fallbackMessage);
    this.name = 'R44PiiBridgeClientError';
    this.status = status;
    this.code = body.code || 'UNKNOWN_ERROR';
    this.retryable = Boolean(body.retryable);
    this.correlationId = body.correlationId;
  }
}

export class R34NeuralPiiToRedactionBridgeAdapter {
  private readonly baseUrl: string;
  private readonly basePath: string;
  private readonly tenantId: string;
  private readonly accessToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R44ClientOptions) {
    this.baseUrl = (options.baseUrl || '').replace(/\/+$/, '');
    this.basePath = (options.basePath || R44_PRIMARY_BASE_PATH).replace(/\/+$/, '');
    this.tenantId = options.tenantId;
    this.accessToken = options.accessToken;
    this.fetchImpl = options.fetchImpl || fetch;
  }

  private buildHeaders(
    correlationId?: string,
    idempotencyKey?: string,
    includeJson = false,
  ): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      Authorization: `Bearer ${this.accessToken}`,
      'X-Tenant-Id': this.tenantId,
      'Cache-Control': 'no-store',
    };
    if (includeJson) {
      headers['Content-Type'] = 'application/json';
    }
    if (correlationId) {
      headers['X-Correlation-Id'] = correlationId;
    }
    if (idempotencyKey) {
      headers['Idempotency-Key'] = idempotencyKey;
    }
    return headers;
  }

  private async requestJson<T>(
    path: string,
    init: RequestInit,
  ): Promise<{ data: T; status: number; headers: Headers }> {
    const response = await this.fetchImpl(`${this.baseUrl}${this.basePath}${path}`, init);
    if (!response.ok) {
      let parsed: Partial<R44ApiError> = {};
      try {
        parsed = (await response.json()) as Partial<R44ApiError>;
      } catch {
        parsed = {};
      }
      throw new R44PiiBridgeClientError(
        response.status,
        parsed,
        `Request failed with status ${response.status}`,
      );
    }
    const data = (await response.json()) as T;
    return { data, status: response.status, headers: response.headers };
  }

  async createBridge(
    payload: R44CreateBridgeRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ bridge: R44BridgeRecord; replayed: boolean; status: number }> {
    const { data, status, headers } = await this.requestJson<R44BridgeRecord>('', {
      method: 'POST',
      headers: this.buildHeaders(correlationId, idempotencyKey, true),
      body: JSON.stringify(payload),
    });
    const replayed = headers.get('X-Idempotency-Replayed') === 'true' || status === 200;
    return { bridge: data, replayed, status };
  }

  async listBridges(
    limit = 50,
    correlationId?: string,
  ): Promise<{ items: R44BridgeRecord[]; count: number; correlationId: string }> {
    const { data } = await this.requestJson<{
      items: R44BridgeRecord[];
      count: number;
      correlationId: string;
    }>(`?limit=${encodeURIComponent(String(limit))}`, {
      method: 'GET',
      headers: this.buildHeaders(correlationId),
    });
    return data;
  }

  async getBridge(id: string, correlationId?: string): Promise<R44BridgeRecord> {
    const { data } = await this.requestJson<R44BridgeRecord>(
      `/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.buildHeaders(correlationId),
      },
    );
    return data;
  }

  async updateBridge(
    id: string,
    payload: R44UpdateBridgeRequest,
    correlationId?: string,
  ): Promise<R44BridgeRecord> {
    const { data } = await this.requestJson<R44BridgeRecord>(
      `/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.buildHeaders(correlationId, undefined, true),
        body: JSON.stringify(payload),
      },
    );
    return data;
  }

  async deleteBridge(
    id: string,
    correlationId?: string,
  ): Promise<{ deleted: boolean; id: string; correlationId: string }> {
    const { data } = await this.requestJson<{
      deleted: boolean;
      id: string;
      correlationId: string;
    }>(`/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.buildHeaders(correlationId),
    });
    return data;
  }

  async listUsage(
    id: string,
    limit = 100,
    correlationId?: string,
  ): Promise<{
    bridgeId: string;
    entries: R44UsageLedgerEntry[];
    count: number;
    correlationId: string;
  }> {
    const { data } = await this.requestJson<{
      bridgeId: string;
      entries: R44UsageLedgerEntry[];
      count: number;
      correlationId: string;
    }>(`/${encodeURIComponent(id)}/usage?limit=${encodeURIComponent(String(limit))}`, {
      method: 'GET',
      headers: this.buildHeaders(correlationId),
    });
    return data;
  }

  getEventsUrl(): string {
    return `${this.baseUrl}${this.basePath}/events`;
  }
}
