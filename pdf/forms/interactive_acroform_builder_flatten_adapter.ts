/**
 * TypeScript client adapter for R43-F55 (Interactive AcroForm Builder & Flatten).
 */

export type FlattenMode =
  | 'KEEP_INTERACTIVE'
  | 'FLATTEN_APPEARANCE'
  | 'FLATTEN_RASTER_LOCK';

export type FormStatus = 'DRAFT' | 'PUBLISHED' | 'FLATTENED' | 'ARCHIVED';

export interface CreateAcroFormRequest {
  formName: string;
  fieldCount: number;
  flattenMode: FlattenMode;
  enableCalculationJs: boolean;
  schemaSha256: string;
  idempotencyKey?: string;
}

export interface UpdateAcroFormRequest {
  formName?: string;
  fieldCount?: number;
  flattenMode?: FlattenMode;
  enableCalculationJs?: boolean;
  schemaSha256?: string;
  status?: FormStatus;
  version: number;
}

export interface AcroFormTemplateRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  formName: string;
  fieldCount: number;
  flattenMode: FlattenMode;
  enableCalculationJs: boolean;
  schemaSha256: string;
  formHmac: string;
  status: FormStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  formId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  fieldCount: number;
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

export interface AcroFormAdapterConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export const R55_PRIMARY_ROUTE =
  '/api/v2/rj_stirling_pdf/interactive-acroform-builder-flatten';
export const R55_ALIAS_ROUTE = '/api/v2/rj_stirling_pdf/acroform-builder';

export class InteractiveAcroFormBuilderFlattenAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: AcroFormAdapterConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, '');
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createTemplate(
    payload: CreateAcroFormRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ record: AcroFormTemplateRecord; replayed: boolean; etag: string | null }> {
    const res = await this.fetchImpl(`${this.baseUrl}${R55_PRIMARY_ROUTE}`, {
      method: 'POST',
      headers: this.headers(idempotencyKey, correlationId, true),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`createTemplate failed with HTTP ${res.status}: ${await res.text()}`);
    }
    const record = (await res.json()) as AcroFormTemplateRecord;
    return {
      record,
      replayed: res.headers.get('X-Idempotency-Replayed') === 'true',
      etag: res.headers.get('ETag'),
    };
  }

  async listTemplates(limit = 50, offset = 0): Promise<ListResponse<AcroFormTemplateRecord>> {
    const url = `${this.baseUrl}${R55_PRIMARY_ROUTE}?limit=${encodeURIComponent(String(limit))}&offset=${encodeURIComponent(String(offset))}`;
    const res = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`listTemplates failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<AcroFormTemplateRecord>;
  }

  async getTemplate(id: string): Promise<AcroFormTemplateRecord> {
    const res = await this.fetchImpl(`${this.baseUrl}${R55_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`getTemplate failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as AcroFormTemplateRecord;
  }

  async updateTemplate(
    id: string,
    payload: UpdateAcroFormRequest,
    correlationId?: string,
  ): Promise<AcroFormTemplateRecord> {
    const res = await this.fetchImpl(`${this.baseUrl}${R55_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: this.headers(undefined, correlationId, true),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`updateTemplate failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as AcroFormTemplateRecord;
  }

  async deleteTemplate(id: string, correlationId?: string): Promise<void> {
    const res = await this.fetchImpl(`${this.baseUrl}${R55_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.headers(undefined, correlationId),
    });
    if (!res.ok && res.status !== 204) {
      throw new Error(`deleteTemplate failed with HTTP ${res.status}: ${await res.text()}`);
    }
  }

  async listUsage(formId?: string, limit = 50): Promise<ListResponse<UsageLedgerRecord>> {
    const params = new URLSearchParams({ limit: String(limit) });
    if (formId) {
      params.set('formId', formId);
    }
    const res = await this.fetchImpl(`${this.baseUrl}${R55_PRIMARY_ROUTE}/usage?${params.toString()}`, {
      method: 'GET',
      headers: this.headers(),
    });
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
