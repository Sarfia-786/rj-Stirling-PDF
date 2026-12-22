export interface ModuleEdge {
  fromModule: string;
  toModule: string;
}

export interface PlatformIntegrationRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  manifestName: string;
  rolloutStage: 'CANARY' | 'STAGED' | 'GLOBAL';
  healthQuorumPct: number;
  moduleNodes: string[];
  moduleEdges: ModuleEdge[];
  attestationHmac: string;
  status: 'ACTIVE' | 'VERIFYING' | 'PAUSED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateIntegrationPayload {
  manifestName: string;
  rolloutStage: 'CANARY' | 'STAGED' | 'GLOBAL';
  healthQuorumPct: number;
  moduleNodes: string[];
  moduleEdges?: ModuleEdge[];
  status?: 'ACTIVE' | 'VERIFYING' | 'PAUSED';
}

export interface UpdateIntegrationPayload {
  expectedVersion: number;
  manifestName?: string;
  rolloutStage?: 'CANARY' | 'STAGED' | 'GLOBAL';
  healthQuorumPct?: number;
  moduleNodes?: string[];
  moduleEdges?: ModuleEdge[];
  status?: 'ACTIVE' | 'VERIFYING' | 'PAUSED';
}

export class PlatformIntegrationAdapter {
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
    payload: CreateIntegrationPayload,
    idempotencyKey: string,
  ): Promise<PlatformIntegrationRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/platform-integration`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`PlatformIntegration create failed: ${res.status}`);
    return res.json() as Promise<PlatformIntegrationRecord>;
  }

  async list(status?: string): Promise<{ tenantId: string; count: number; items: PlatformIntegrationRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/platform-integration${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`PlatformIntegration list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: PlatformIntegrationRecord[] }>;
  }

  async update(id: string, payload: UpdateIntegrationPayload): Promise<PlatformIntegrationRecord> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/platform-integration/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) throw new Error(`PlatformIntegration update failed: ${res.status}`);
    return res.json() as Promise<PlatformIntegrationRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/platform-integration/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(),
      },
    );
    if (!res.ok) throw new Error(`PlatformIntegration delete failed: ${res.status}`);
  }
}
