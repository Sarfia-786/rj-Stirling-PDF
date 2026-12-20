export interface PreflightRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  jobName: string;
  impositionMode: 'BOOKLET_SADDLE' | 'NUP_2X1' | 'NUP_2X2' | 'CROP_BLEED';
  bleedMm: number;
  colorSpace: 'CMYK_PDFX4' | 'CMYK_PDFX1A' | 'GRAYSCALE' | 'SRGB';
  minImageDpi: number;
  preflightHmac: string;
  status: 'READY' | 'PASSED' | 'FAILED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class BookletNupPrintPreflightAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: PreflightRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/print-preflight${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`PrintPreflight list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: PreflightRecord[] }>;
  }
}
