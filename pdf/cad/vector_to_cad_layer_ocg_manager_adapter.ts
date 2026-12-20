export interface OcgLayerRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  blueprintName: string;
  exportFormat: 'DXF_R2018' | 'SVG_11' | 'PDF_OCG_FILTERED';
  layerCount: number;
  preserveScaleUnits: boolean;
  flattenHiddenLayers: boolean;
  ocgHmac: string;
  status: 'DRAFT' | 'EXPORTED' | 'VERIFIED' | 'ARCHIVED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateOcgLayerRequest {
  idempotencyKey?: string;
  blueprintName: string;
  exportFormat: 'DXF_R2018' | 'SVG_11' | 'PDF_OCG_FILTERED';
  layerCount: number;
  preserveScaleUnits?: boolean;
  flattenHiddenLayers?: boolean;
  status?: 'DRAFT' | 'EXPORTED' | 'VERIFIED' | 'ARCHIVED';
}

export interface UpdateOcgLayerRequest {
  expectedVersion: number;
  blueprintName?: string;
  layerCount?: number;
  preserveScaleUnits?: boolean;
  flattenHiddenLayers?: boolean;
  status?: 'DRAFT' | 'EXPORTED' | 'VERIFIED' | 'ARCHIVED';
}

export class VectorToCadOcgLayerAdapter {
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
    if (idempotencyKey) h['Idempotency-Key'] = idempotencyKey;
    return h;
  }

  async list(status?: string): Promise<{ tenantId: string; count: number; items: OcgLayerRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/ocg-cad-layer${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`OcgCadLayer list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: OcgLayerRecord[] }>;
  }

  async create(body: CreateOcgLayerRequest, idempotencyKey: string): Promise<OcgLayerRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/ocg-cad-layer`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(body),
    });
    if (!res.ok) throw new Error(`OcgCadLayer create failed: ${res.status}`);
    return res.json() as Promise<OcgLayerRecord>;
  }

  async update(id: string, body: UpdateOcgLayerRequest): Promise<OcgLayerRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/ocg-cad-layer/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: this.headers(),
      body: JSON.stringify(body),
    });
    if (!res.ok) throw new Error(`OcgCadLayer update failed: ${res.status}`);
    return res.json() as Promise<OcgLayerRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/ocg-cad-layer/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`OcgCadLayer delete failed: ${res.status}`);
  }
}
