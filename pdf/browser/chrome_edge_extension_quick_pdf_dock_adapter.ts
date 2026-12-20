/**
 * R43-F74: Chrome/Edge Extension Quick-PDF Dock Adapter
 * Strongly-typed TypeScript client for /api/v2/rj_stirling_pdf/extension-quick-dock
 */

export type BrowserTarget = 'CHROME_MV3' | 'EDGE_MV3' | 'ENTERPRISE_GPO';

export type DockDefaultAction = 'PRINT_TO_PDF' | 'MERGE_TABS' | 'REDACT_CLIP' | 'OCR_CAPTURE';

export type ExtDockStatus = 'DRAFT' | 'ACTIVE' | 'REVOKED' | 'ARCHIVED';

export interface ExtDockRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  dockName: string;
  browserTarget: BrowserTarget;
  defaultAction: DockDefaultAction;
  maxTabBatch: number;
  requireDomainAllowlist: boolean;
  dockHmac: string;
  status: ExtDockStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateExtDockRequest {
  idempotencyKey?: string;
  dockName: string;
  browserTarget: BrowserTarget;
  defaultAction: DockDefaultAction;
  maxTabBatch: number;
  requireDomainAllowlist?: boolean;
  status?: ExtDockStatus;
}

export interface UpdateExtDockRequest {
  expectedVersion: number;
  dockName?: string;
  browserTarget?: BrowserTarget;
  defaultAction?: DockDefaultAction;
  maxTabBatch?: number;
  requireDomainAllowlist?: boolean;
  status?: ExtDockStatus;
}

export interface ListExtDocksResponse {
  tenantId: string;
  count: number;
  items: ExtDockRecord[];
}

export interface ExtDockUsageEntry {
  id: string;
  tenantId: string;
  dockId: string | null;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  maxTabBatch: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface ExtDockUsageSummary {
  tenantId: string;
  totalOperations: number;
  operationsByType: Record<string, number>;
  recentEntries: ExtDockUsageEntry[];
}

export interface ExtDockAdapterConfig {
  baseUrl: string;
  tenantId: string;
  getBearerToken: () => Promise<string> | string;
  useCanonicalRoute?: boolean;
}

export class ChromeEdgeExtDockAdapter {
  private readonly endpoint: string;
  private readonly tenantId: string;
  private readonly getBearerToken: () => Promise<string> | string;

  constructor(config: ExtDockAdapterConfig) {
    const trimmedBase = config.baseUrl.replace(/\/+$/, '');
    const route = config.useCanonicalRoute
      ? '/api/v2/rj_stirling_pdf/chrome-edge-extension-quick-pdf-dock'
      : '/api/v2/rj_stirling_pdf/extension-quick-dock';
    this.endpoint = `${trimmedBase}${route}`;
    this.tenantId = config.tenantId;
    this.getBearerToken = config.getBearerToken;
  }

  private async buildHeaders(extra?: Record<string, string>): Promise<Record<string, string>> {
    const token = await this.getBearerToken();
    return {
      Authorization: `Bearer ${token}`,
      'X-Tenant-Id': this.tenantId,
      'Content-Type': 'application/json',
      ...extra,
    };
  }

  async createDock(
    payload: CreateExtDockRequest,
    idempotencyKey: string,
  ): Promise<{ record: ExtDockRecord; replayed: boolean }> {
    const headers = await this.buildHeaders({ 'Idempotency-Key': idempotencyKey });
    const response = await fetch(this.endpoint, {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
    });
    if (!response.ok) {
      throw new Error(`createDock failed with status ${response.status}`);
    }
    const record = (await response.json()) as ExtDockRecord;
    const replayed = response.headers.get('X-Idempotency-Replayed') === 'true';
    return { record, replayed };
  }

  async listDocks(params?: {
    status?: ExtDockStatus;
    limit?: number;
    offset?: number;
  }): Promise<ListExtDocksResponse> {
    const url = new URL(this.endpoint);
    if (params?.status) url.searchParams.set('status', params.status);
    if (params?.limit !== undefined) url.searchParams.set('limit', String(params.limit));
    if (params?.offset !== undefined) url.searchParams.set('offset', String(params.offset));
    const response = await fetch(url.toString(), {
      method: 'GET',
      headers: await this.buildHeaders(),
    });
    if (!response.ok) {
      throw new Error(`listDocks failed with status ${response.status}`);
    }
    return (await response.json()) as ListExtDocksResponse;
  }

  async getDock(id: string): Promise<ExtDockRecord> {
    const response = await fetch(`${this.endpoint}/${encodeURIComponent(id)}`, {
      method: 'GET',
      headers: await this.buildHeaders(),
    });
    if (!response.ok) {
      throw new Error(`getDock failed with status ${response.status}`);
    }
    return (await response.json()) as ExtDockRecord;
  }

  async updateDock(id: string, payload: UpdateExtDockRequest): Promise<ExtDockRecord> {
    const response = await fetch(`${this.endpoint}/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: await this.buildHeaders(),
      body: JSON.stringify(payload),
    });
    if (!response.ok) {
      throw new Error(`updateDock failed with status ${response.status}`);
    }
    return (await response.json()) as ExtDockRecord;
  }

  async deleteDock(id: string): Promise<void> {
    const response = await fetch(`${this.endpoint}/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: await this.buildHeaders(),
    });
    if (!response.ok && response.status !== 204) {
      throw new Error(`deleteDock failed with status ${response.status}`);
    }
  }

  async getUsage(limit?: number): Promise<ExtDockUsageSummary> {
    const url = new URL(`${this.endpoint}/usage`);
    if (limit !== undefined) url.searchParams.set('limit', String(limit));
    const response = await fetch(url.toString(), {
      method: 'GET',
      headers: await this.buildHeaders(),
    });
    if (!response.ok) {
      throw new Error(`getUsage failed with status ${response.status}`);
    }
    return (await response.json()) as ExtDockUsageSummary;
  }
}
