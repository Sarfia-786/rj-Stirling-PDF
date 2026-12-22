export type PadesLevel = 'B_B' | 'B_T' | 'B_LT' | 'B_LTA';
export type TsaProfile = 'RFC3161_SHA256' | 'RFC3161_SHA384' | 'RFC3161_SHA512';
export type LtvPrepStatus = 'READY' | 'PREPARED' | 'LOCKED' | 'REVOKED';

export interface LtvPrepJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  documentName: string;
  signatureFieldCount: number;
  padesLevel: PadesLevel;
  tsaProfile: TsaProfile;
  embedDssRevocation: boolean;
  prepDigestHmac: string;
  status: LtvPrepStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateLtvPrepJobPayload {
  documentName: string;
  signatureFieldCount: number;
  padesLevel: PadesLevel;
  tsaProfile: TsaProfile;
  embedDssRevocation?: boolean;
  status?: LtvPrepStatus;
}

export interface UpdateLtvPrepJobPayload {
  expectedVersion: number;
  documentName?: string;
  signatureFieldCount?: number;
  padesLevel?: PadesLevel;
  tsaProfile?: TsaProfile;
  embedDssRevocation?: boolean;
  status?: LtvPrepStatus;
}

export class LtvPrepAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken: string;
  private readonly tenantId: string;

  constructor(baseUrl: string, bearerToken: string, tenantId: string) {
    this.baseUrl = baseUrl.replace(/\/$/, '');
    this.bearerToken = bearerToken;
    this.tenantId = tenantId;
  }

  private headers(idempotencyKey?: string): Record<string, string> {
    const h: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      'Content-Type': 'application/json',
    };
    if (idempotencyKey) {
      h['Idempotency-Key'] = idempotencyKey;
    }
    return h;
  }

  async create(
    payload: CreateLtvPrepJobPayload,
    idempotencyKey: string,
  ): Promise<LtvPrepJobRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/ltv-prep`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`LTV prep create failed: ${res.status}`);
    return res.json() as Promise<LtvPrepJobRecord>;
  }

  async list(status?: LtvPrepStatus): Promise<{ tenantId: string; count: number; items: LtvPrepJobRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/ltv-prep${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`LTV prep list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: LtvPrepJobRecord[] }>;
  }

  async get(id: string): Promise<LtvPrepJobRecord> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/ltv-prep/${encodeURIComponent(id)}`,
      {
        headers: this.headers(),
      },
    );
    if (!res.ok) throw new Error(`LTV prep get failed: ${res.status}`);
    return res.json() as Promise<LtvPrepJobRecord>;
  }

  async update(id: string, payload: UpdateLtvPrepJobPayload): Promise<LtvPrepJobRecord> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/ltv-prep/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) throw new Error(`LTV prep update failed: ${res.status}`);
    return res.json() as Promise<LtvPrepJobRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/ltv-prep/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(),
      },
    );
    if (!res.ok) throw new Error(`LTV prep delete failed: ${res.status}`);
  }
}
