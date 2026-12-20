export type EmlPackSourceFormat = 'EML' | 'MSG' | 'MBOX' | 'MIME_BUNDLE';

export type EmlPackStatus = 'DRAFT' | 'PACKAGED' | 'SEALED' | 'ARCHIVED';

export interface CreateEmlPackRequest {
  idempotencyKey: string;
  packName: string;
  sourceFormat: EmlPackSourceFormat;
  attachmentCount: number;
  embedAttachmentsAsPdfa3: boolean;
  stripTrackingPixels: boolean;
  rawPayload?: string;
}

export interface UpdateEmlPackRequest {
  packName?: string;
  sourceFormat?: EmlPackSourceFormat;
  attachmentCount?: number;
  embedAttachmentsAsPdfa3?: boolean;
  stripTrackingPixels?: boolean;
  status?: EmlPackStatus;
  expectedVersion: number;
}

export interface EmlPackRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  packName: string;
  sourceFormat: EmlPackSourceFormat;
  attachmentCount: number;
  embedAttachmentsAsPdfa3: boolean;
  stripTrackingPixels: boolean;
  packHmac: string;
  status: EmlPackStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface EmlPackUsageEvent {
  id: string;
  tenantId: string;
  packId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  attachmentCount: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface EmlPackAdapterOptions {
  baseUrl: string;
  tenantId: string;
  authToken?: string;
  useShortBasePath?: boolean;
  fetchImpl?: typeof fetch;
}

const PRIMARY_BASE_PATH = '/api/v2/rj_stirling_pdf/portfolio-attachment-email-eml-pack';
const SHORT_BASE_PATH = '/api/v2/rj_stirling_pdf/eml-pack';

export class PortfolioAttachmentEmailEmlPackAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly authToken?: string;
  private readonly basePath: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: EmlPackAdapterOptions) {
    this.baseUrl = options.baseUrl.replace(/\/+$/, '');
    this.tenantId = options.tenantId;
    this.authToken = options.authToken;
    this.basePath = options.useShortBasePath ? SHORT_BASE_PATH : PRIMARY_BASE_PATH;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private buildHeaders(correlationId?: string, idempotencyKey?: string): Record<string, string> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      'X-Tenant-Id': this.tenantId,
    };
    if (this.authToken) {
      headers.Authorization = `Bearer ${this.authToken}`;
    }
    if (correlationId) {
      headers['X-Correlation-Id'] = correlationId;
    }
    if (idempotencyKey) {
      headers['X-Idempotency-Key'] = idempotencyKey;
    }
    return headers;
  }

  async createPack(
    request: CreateEmlPackRequest,
    correlationId?: string,
  ): Promise<EmlPackRecord> {
    const res = await this.fetchImpl(`${this.baseUrl}${this.basePath}`, {
      method: 'POST',
      headers: this.buildHeaders(correlationId, request.idempotencyKey),
      body: JSON.stringify(request),
    });
    if (!res.ok) {
      const detail = await res.text();
      throw new Error(`Failed to create EML pack (${res.status}): ${detail}`);
    }
    return (await res.json()) as EmlPackRecord;
  }

  async getPack(packId: string, correlationId?: string): Promise<EmlPackRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${this.basePath}/${encodeURIComponent(packId)}`,
      {
        method: 'GET',
        headers: this.buildHeaders(correlationId),
      },
    );
    if (!res.ok) {
      const detail = await res.text();
      throw new Error(`Failed to get EML pack ${packId} (${res.status}): ${detail}`);
    }
    return (await res.json()) as EmlPackRecord;
  }

  async listPacks(
    status?: EmlPackStatus,
    limit = 50,
    correlationId?: string,
  ): Promise<EmlPackRecord[]> {
    const params = new URLSearchParams();
    if (status) {
      params.set('status', status);
    }
    params.set('limit', String(limit));
    const res = await this.fetchImpl(
      `${this.baseUrl}${this.basePath}?${params.toString()}`,
      {
        method: 'GET',
        headers: this.buildHeaders(correlationId),
      },
    );
    if (!res.ok) {
      const detail = await res.text();
      throw new Error(`Failed to list EML packs (${res.status}): ${detail}`);
    }
    return (await res.json()) as EmlPackRecord[];
  }

  async updatePack(
    packId: string,
    request: UpdateEmlPackRequest,
    correlationId?: string,
  ): Promise<EmlPackRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${this.basePath}/${encodeURIComponent(packId)}`,
      {
        method: 'PATCH',
        headers: this.buildHeaders(correlationId),
        body: JSON.stringify(request),
      },
    );
    if (!res.ok) {
      const detail = await res.text();
      throw new Error(`Failed to update EML pack ${packId} (${res.status}): ${detail}`);
    }
    return (await res.json()) as EmlPackRecord;
  }

  async deletePack(packId: string, correlationId?: string): Promise<void> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${this.basePath}/${encodeURIComponent(packId)}`,
      {
        method: 'DELETE',
        headers: this.buildHeaders(correlationId),
      },
    );
    if (!res.ok) {
      const detail = await res.text();
      throw new Error(`Failed to delete EML pack ${packId} (${res.status}): ${detail}`);
    }
  }

  async listUsage(packId: string, correlationId?: string): Promise<EmlPackUsageEvent[]> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${this.basePath}/${encodeURIComponent(packId)}/usage`,
      {
        method: 'GET',
        headers: this.buildHeaders(correlationId),
      },
    );
    if (!res.ok) {
      const detail = await res.text();
      throw new Error(`Failed to list usage for EML pack ${packId} (${res.status}): ${detail}`);
    }
    return (await res.json()) as EmlPackUsageEvent[];
  }
}
