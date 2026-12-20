export type FederatedAccessScope = 'READ_ONLY' | 'DERIVATIVE' | 'FULL_SYNC';
export type FederatedShareStatus = 'ACTIVE' | 'PAUSED' | 'REVOKED';

export interface FederatedShareRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  targetOrgId: string;
  datasetSlug: string;
  accessScope: FederatedAccessScope;
  revenueShareBps: number;
  manifestSha256: string;
  shareTokenHmac: string;
  expiresAt: string;
  status: FederatedShareStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateShareRequest {
  targetOrgId: string;
  datasetSlug: string;
  accessScope: FederatedAccessScope;
  revenueShareBps: number;
  manifestSha256: string;
  expiresAt: string;
}

export interface UpdateShareRequest {
  expectedVersion: number;
  accessScope?: FederatedAccessScope;
  revenueShareBps?: number;
  status?: FederatedShareStatus;
  expiresAt?: string;
}

export interface UsageEntry {
  id: string;
  tenantId: string;
  shareId: string | null;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  revenueShareBps: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface UsageSummaryResponse {
  tenantId: string;
  totalEvents: number;
  createCount: number;
  replayCount: number;
  updateCount: number;
  deleteCount: number;
  readCount: number;
  totalRevenueShareBps: number;
  recentEvents: UsageEntry[];
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  specversion: '1.0';
  id: string;
  source: string;
  type: string;
  time: string;
  datacontenttype: string;
  subject: string;
  data: T;
}

export interface FederationClientConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export class FederationApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string,
    message: string,
    public readonly retryable: boolean,
    public readonly correlationId?: string,
  ) {
    super(message);
    this.name = 'FederationApiError';
  }
}

export const FEDERATED_SHARING_BASE_PATH = '/api/v2/rj_stirling_pdf/federated-sharing';

export class CrossOrgFederatedSharingAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchFn: typeof fetch;

  constructor(config: FederationClientConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, '');
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.fetchFn = config.fetchImpl ?? fetch;
  }

  private buildHeaders(extra?: Record<string, string>): Headers {
    const headers = new Headers({
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      Accept: 'application/json',
      ...extra,
    });
    return headers;
  }

  private async handleError(response: Response): Promise<never> {
    let code = 'HTTP_ERROR';
    let message = response.statusText || `Request failed with status ${response.status}`;
    let retryable = response.status === 429 || response.status >= 500;
    let correlationId = response.headers.get('X-Correlation-Id') ?? undefined;
    try {
      const payload = (await response.json()) as {
        code?: string;
        message?: string;
        retryable?: boolean;
        correlationId?: string;
      };
      if (payload.code) code = payload.code;
      if (payload.message) message = payload.message;
      if (typeof payload.retryable === 'boolean') retryable = payload.retryable;
      if (payload.correlationId) correlationId = payload.correlationId;
    } catch {
      // Preserve default error envelope when response body is non-JSON.
    }
    throw new FederationApiError(response.status, code, message, retryable, correlationId);
  }

  async createShare(
    idempotencyKey: string,
    payload: CreateShareRequest,
  ): Promise<{ share: FederatedShareRecord; replayed: boolean }> {
    const response = await this.fetchFn(`${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}`, {
      method: 'POST',
      headers: this.buildHeaders({
        'Content-Type': 'application/json',
        'Idempotency-Key': idempotencyKey,
      }),
      body: JSON.stringify(payload),
    });
    if (!response.ok) {
      await this.handleError(response);
    }
    const share = (await response.json()) as FederatedShareRecord;
    return {
      share,
      replayed: response.headers.get('X-Idempotent-Replay') === 'true' || response.status === 200,
    };
  }

  async listShares(status?: FederatedShareStatus): Promise<FederatedShareRecord[]> {
    const query = status ? `?status=${encodeURIComponent(status)}` : '';
    const response = await this.fetchFn(`${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}${query}`, {
      method: 'GET',
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      await this.handleError(response);
    }
    return (await response.json()) as FederatedShareRecord[];
  }

  async getShare(id: string): Promise<FederatedShareRecord> {
    const response = await this.fetchFn(
      `${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.buildHeaders(),
      },
    );
    if (!response.ok) {
      await this.handleError(response);
    }
    return (await response.json()) as FederatedShareRecord;
  }

  async updateShare(id: string, payload: UpdateShareRequest): Promise<FederatedShareRecord> {
    const response = await this.fetchFn(
      `${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.buildHeaders({ 'Content-Type': 'application/json' }),
        body: JSON.stringify(payload),
      },
    );
    if (!response.ok) {
      await this.handleError(response);
    }
    return (await response.json()) as FederatedShareRecord;
  }

  async deleteShare(id: string): Promise<void> {
    const response = await this.fetchFn(
      `${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.buildHeaders(),
      },
    );
    if (!response.ok) {
      await this.handleError(response);
    }
  }

  async getUsageSummary(): Promise<UsageSummaryResponse> {
    const response = await this.fetchFn(`${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}/usage`, {
      method: 'GET',
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      await this.handleError(response);
    }
    return (await response.json()) as UsageSummaryResponse;
  }

  async subscribeEvents(
    onEvent: (event: CloudEventEnvelope) => void,
    signal?: AbortSignal,
  ): Promise<void> {
    const response = await this.fetchFn(`${this.baseUrl}${FEDERATED_SHARING_BASE_PATH}/events`, {
      method: 'GET',
      headers: this.buildHeaders({ Accept: 'text/event-stream' }),
      signal,
    });
    if (!response.ok || !response.body) {
      await this.handleError(response);
    }
    const reader = response.body!.getReader();
    const decoder = new TextDecoder('utf-8');
    let buffer = '';
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const blocks = buffer.split('\n\n');
      buffer = blocks.pop() ?? '';
      for (const block of blocks) {
        const dataLines = block
          .split('\n')
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).trim());
        if (dataLines.length > 0) {
          onEvent(JSON.parse(dataLines.join('\n')) as CloudEventEnvelope);
        }
      }
    }
  }
}
