export interface RedactionRegion {
  page: number;
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface StreamRasterRedactionRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  documentName: string;
  sourceDocSha256: string;
  redactionMode: 'STREAM_AND_RASTER' | 'RASTER_ONLY' | 'GLYPH_PURGE';
  rasterDpi: number;
  regions: RedactionRegion[];
  attestationHmac: string;
  status: 'QUEUED' | 'REDACTED' | 'VERIFIED' | 'REVOKED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateRedactionPayload {
  documentName: string;
  sourceDocSha256: string;
  redactionMode: 'STREAM_AND_RASTER' | 'RASTER_ONLY' | 'GLYPH_PURGE';
  rasterDpi: number;
  regions: RedactionRegion[];
  status?: 'QUEUED' | 'REDACTED' | 'VERIFIED' | 'REVOKED';
}

export interface UpdateRedactionPayload {
  expectedVersion: number;
  documentName?: string;
  redactionMode?: 'STREAM_AND_RASTER' | 'RASTER_ONLY' | 'GLYPH_PURGE';
  rasterDpi?: number;
  regions?: RedactionRegion[];
  status?: 'QUEUED' | 'REDACTED' | 'VERIFIED' | 'REVOKED';
}

export class StreamRasterRedactAdapter {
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
    payload: CreateRedactionPayload,
    idempotencyKey: string,
  ): Promise<StreamRasterRedactionRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/stream-raster-redact`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`StreamRasterRedact create failed: ${res.status}`);
    return res.json() as Promise<StreamRasterRedactionRecord>;
  }

  async list(status?: string): Promise<{ tenantId: string; count: number; items: StreamRasterRedactionRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/stream-raster-redact${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`StreamRasterRedact list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: StreamRasterRedactionRecord[] }>;
  }

  async update(id: string, payload: UpdateRedactionPayload): Promise<StreamRasterRedactionRecord> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/stream-raster-redact/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) throw new Error(`StreamRasterRedact update failed: ${res.status}`);
    return res.json() as Promise<StreamRasterRedactionRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/stream-raster-redact/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(),
      },
    );
    if (!res.ok) throw new Error(`StreamRasterRedact delete failed: ${res.status}`);
  }
}
