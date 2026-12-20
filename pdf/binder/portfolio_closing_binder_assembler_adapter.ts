/**
 * TypeScript client adapter for R43-F63 (Portfolio & Closing-Binder Assembler).
 */

export type BinderMode = 'PDF_PORTFOLIO' | 'MERGED_INDEXED' | 'HYPERLINKED_ZIP';

export type BinderStatus = 'DRAFT' | 'ASSEMBLED' | 'SEALED' | 'ARCHIVED';

export interface CreateBinderRequest {
  binderTitle: string;
  binderMode: BinderMode;
  documentCount: number;
  includeBatesIndex?: boolean;
  includeCoverTabs?: boolean;
  idempotencyKey?: string;
}

export interface UpdateBinderRequest {
  binderTitle?: string;
  binderMode?: BinderMode;
  documentCount?: number;
  includeBatesIndex?: boolean;
  includeCoverTabs?: boolean;
  status?: BinderStatus;
  version: number;
}

export interface ClosingBinderRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  binderTitle: string;
  binderMode: BinderMode;
  documentCount: number;
  includeBatesIndex: boolean;
  includeCoverTabs: boolean;
  manifestHmac: string;
  status: BinderStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  binderId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  documentCount: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface ListResponse<T> {
  tenantId: string;
  count: number;
  items: T[];
}

export interface BinderAdapterConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export const R63_PRIMARY_ROUTE =
  '/api/v2/rj_stirling_pdf/portfolio-closing-binder-assembler';
export const R63_ALIAS_ROUTE = '/api/v2/rj_stirling_pdf/closing-binder';

export class PortfolioClosingBinderAssemblerAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: BinderAdapterConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, '');
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createBinder(
    payload: CreateBinderRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ record: ClosingBinderRecord; replayed: boolean; etag: string | null }> {
    const res = await this.fetchImpl(`${this.baseUrl}${R63_PRIMARY_ROUTE}`, {
      method: 'POST',
      headers: this.headers(idempotencyKey, correlationId, true),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`createBinder failed with HTTP ${res.status}: ${await res.text()}`);
    }
    const record = (await res.json()) as ClosingBinderRecord;
    return {
      record,
      replayed: res.headers.get('X-Idempotency-Replayed') === 'true',
      etag: res.headers.get('ETag'),
    };
  }

  async listBinders(limit = 50, offset = 0): Promise<ListResponse<ClosingBinderRecord>> {
    const url = `${this.baseUrl}${R63_PRIMARY_ROUTE}?limit=${encodeURIComponent(String(limit))}&offset=${encodeURIComponent(String(offset))}`;
    const res = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`listBinders failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<ClosingBinderRecord>;
  }

  async getBinder(id: string): Promise<ClosingBinderRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R63_PRIMARY_ROUTE}/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`getBinder failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ClosingBinderRecord;
  }

  async updateBinder(
    id: string,
    payload: UpdateBinderRequest,
    correlationId?: string,
  ): Promise<ClosingBinderRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R63_PRIMARY_ROUTE}/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(undefined, correlationId, true),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) {
      throw new Error(`updateBinder failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ClosingBinderRecord;
  }

  async deleteBinder(id: string, correlationId?: string): Promise<void> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R63_PRIMARY_ROUTE}/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(undefined, correlationId),
      },
    );
    if (!res.ok && res.status !== 204) {
      throw new Error(`deleteBinder failed with HTTP ${res.status}: ${await res.text()}`);
    }
  }

  async listUsage(binderId?: string, limit = 50): Promise<ListResponse<UsageLedgerRecord>> {
    const params = new URLSearchParams({ limit: String(limit) });
    if (binderId) {
      params.set('binderId', binderId);
    }
    const res = await this.fetchImpl(
      `${this.baseUrl}${R63_PRIMARY_ROUTE}/usage?${params.toString()}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`listUsage failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<UsageLedgerRecord>;
  }

  private headers(
    idempotencyKey?: string,
    correlationId?: string,
    jsonBody = false,
  ): Record<string, string> {
    const h: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
    };
    if (jsonBody) {
      h['Content-Type'] = 'application/json';
    }
    if (idempotencyKey) {
      h['Idempotency-Key'] = idempotencyKey;
    }
    if (correlationId) {
      h['X-Correlation-Id'] = correlationId;
    }
    return h;
  }
}
