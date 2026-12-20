/**
 * TypeScript adapter for R43-F57 (Corrupt & Truncated PDF XRef Repair, Part of #6).
 *
 * Calls the production Spring Boot endpoints backed by JDBC persistence and
 * PlatformAuthGuard RBAC. Uses standard Fetch API and Web Crypto compatible headers.
 */

export type RepairMode =
  | 'XREF_REBUILD'
  | 'STREAM_RECOVER'
  | 'TRUNCATION_SALVAGE'
  | 'DEEP_HEURISTIC';

export type RepairStatus =
  | 'QUEUED'
  | 'REPAIRED'
  | 'PARTIAL'
  | 'UNRECOVERABLE';

export interface CreateXrefRepairInput {
  sourceDocSha256: string;
  repairMode: RepairMode;
  recoveredObjectsCount?: number;
  linearizeOutput?: boolean;
  idempotencyKey?: string;
}

export interface UpdateXrefRepairInput {
  repairMode?: RepairMode;
  recoveredObjectsCount?: number;
  linearizeOutput?: boolean;
  status?: RepairStatus;
  version: number;
}

export interface XrefRepairRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  sourceDocSha256: string;
  repairMode: RepairMode;
  recoveredObjectsCount: number;
  linearizeOutput: boolean;
  repairHmac: string;
  status: RepairStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  repairId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string;
  recoveredObjectsCount: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface ListXrefRepairsResponse {
  tenantId: string;
  count: number;
  items: XrefRepairRecord[];
}

export interface XrefRepairAdapterOptions {
  baseUrl?: string;
  bearerToken: string;
  tenantId: string;
  fetchImpl?: typeof fetch;
}

export const PRIMARY_XREF_REPAIR_PATH =
  '/api/v2/rj_stirling_pdf/corrupt-truncated-pdf-xref-repair';
export const ALIAS_XREF_REPAIR_PATH = '/api/v2/rj_stirling_pdf/xref-repair';

export class CorruptTruncatedPdfXrefRepairAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken: string;
  private readonly tenantId: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: XrefRepairAdapterOptions) {
    if (!options.bearerToken) {
      throw new Error('bearerToken is required');
    }
    if (!options.tenantId) {
      throw new Error('tenantId is required');
    }
    this.baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    this.bearerToken = options.bearerToken;
    this.tenantId = options.tenantId;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private headers(extra?: Record<string, string>): Record<string, string> {
    return {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      'Content-Type': 'application/json',
      Accept: 'application/json',
      ...(extra ?? {}),
    };
  }

  async createRepair(
    input: CreateXrefRepairInput,
    idempotencyKey?: string,
  ): Promise<{ record: XrefRepairRecord; replayed: boolean; status: number }> {
    const key = idempotencyKey ?? input.idempotencyKey;
    const extra: Record<string, string> = {};
    if (key) {
      extra['Idempotency-Key'] = key;
    }
    const res = await this.fetchImpl(
      `${this.baseUrl}${PRIMARY_XREF_REPAIR_PATH}`,
      {
        method: 'POST',
        headers: this.headers(extra),
        body: JSON.stringify(input),
      },
    );
    if (!res.ok) {
      throw new Error(`XRef repair create failed with HTTP ${res.status}`);
    }
    const record = (await res.json()) as XrefRepairRecord;
    const replayed = res.headers.get('X-Idempotency-Replayed') === 'true';
    return { record, replayed, status: res.status };
  }

  async listRepairs(limit = 50, offset = 0): Promise<ListXrefRepairsResponse> {
    const qs = new URLSearchParams({
      limit: String(limit),
      offset: String(offset),
    });
    const res = await this.fetchImpl(
      `${this.baseUrl}${PRIMARY_XREF_REPAIR_PATH}?${qs.toString()}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`XRef repair list failed with HTTP ${res.status}`);
    }
    return (await res.json()) as ListXrefRepairsResponse;
  }

  async getRepair(id: string): Promise<XrefRepairRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${PRIMARY_XREF_REPAIR_PATH}/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`XRef repair get failed with HTTP ${res.status}`);
    }
    return (await res.json()) as XrefRepairRecord;
  }

  async updateRepair(
    id: string,
    input: UpdateXrefRepairInput,
  ): Promise<XrefRepairRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${PRIMARY_XREF_REPAIR_PATH}/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers({ 'If-Match': `"${input.version}"` }),
        body: JSON.stringify(input),
      },
    );
    if (!res.ok) {
      throw new Error(`XRef repair update failed with HTTP ${res.status}`);
    }
    return (await res.json()) as XrefRepairRecord;
  }

  async deleteRepair(id: string): Promise<void> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${PRIMARY_XREF_REPAIR_PATH}/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`XRef repair delete failed with HTTP ${res.status}`);
    }
  }

  async listUsage(id: string, limit = 50): Promise<UsageLedgerRecord[]> {
    const qs = new URLSearchParams({ limit: String(limit) });
    const res = await this.fetchImpl(
      `${this.baseUrl}${PRIMARY_XREF_REPAIR_PATH}/${encodeURIComponent(id)}/usage?${qs.toString()}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`XRef repair usage fetch failed with HTTP ${res.status}`);
    }
    const payload = (await res.json()) as { items?: UsageLedgerRecord[] };
    return payload.items ?? [];
  }
}
