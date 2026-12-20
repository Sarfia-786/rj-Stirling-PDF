export interface CompressionJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  documentName: string;
  codecProfile: 'MRC_JBIG2_LOSSLESS' | 'MRC_JPEG2K_BALANCED' | 'JBIG2_SYMBOL_DICT' | 'JPEG2K_HIGH_RATIO';
  targetDpi: number;
  qualityPct: number;
  preserveTextLayer: boolean;
  sourceBytes: number;
  compressionHmac: string;
  status: 'QUEUED' | 'COMPRESSED' | 'VERIFIED' | 'FAILED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class DeepCompressionAdapter {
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

  async list(): Promise<{ tenantId: string; count: number; items: CompressionJobRecord[] }> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/deep-compression`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`DeepCompression list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: CompressionJobRecord[] }>;
  }
}
