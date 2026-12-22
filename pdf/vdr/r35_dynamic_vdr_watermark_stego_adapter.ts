export interface VdrWatermarkRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  dealRoomId: string;
  viewerEmail: string;
  watermarkTemplate: string;
  opacityPct: number;
  stegoMode: 'LSB_IMAGE' | 'GLYPH_MICROSHIFT' | 'HYBRID_FORENSIC';
  forensicTokenHmac: string;
  status: 'ACTIVE' | 'REVOKED' | 'EXPIRED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateVdrWatermarkPayload {
  dealRoomId: string;
  viewerEmail: string;
  watermarkTemplate: string;
  opacityPct: number;
  stegoMode: 'LSB_IMAGE' | 'GLYPH_MICROSHIFT' | 'HYBRID_FORENSIC';
  status?: 'ACTIVE' | 'REVOKED' | 'EXPIRED';
}

export interface UpdateVdrWatermarkPayload {
  expectedVersion: number;
  watermarkTemplate?: string;
  opacityPct?: number;
  stegoMode?: 'LSB_IMAGE' | 'GLYPH_MICROSHIFT' | 'HYBRID_FORENSIC';
  status?: 'ACTIVE' | 'REVOKED' | 'EXPIRED';
}

export class VdrWatermarkStegoAdapter {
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
    payload: CreateVdrWatermarkPayload,
    idempotencyKey: string,
  ): Promise<VdrWatermarkRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/vdr-watermark-stego`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`VdrWatermarkStego create failed: ${res.status}`);
    return res.json() as Promise<VdrWatermarkRecord>;
  }

  async list(status?: string): Promise<{ tenantId: string; count: number; items: VdrWatermarkRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/vdr-watermark-stego${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`VdrWatermarkStego list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: VdrWatermarkRecord[] }>;
  }

  async update(id: string, payload: UpdateVdrWatermarkPayload): Promise<VdrWatermarkRecord> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/vdr-watermark-stego/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) throw new Error(`VdrWatermarkStego update failed: ${res.status}`);
    return res.json() as Promise<VdrWatermarkRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/vdr-watermark-stego/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(),
      },
    );
    if (!res.ok) throw new Error(`VdrWatermarkStego delete failed: ${res.status}`);
  }
}
