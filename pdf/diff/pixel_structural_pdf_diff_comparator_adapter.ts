export interface PdfDiffRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  baselineDocSha256: string;
  candidateDocSha256: string;
  diffMode: 'PIXEL_ONLY' | 'STRUCTURAL_DOM' | 'HYBRID_PIXEL_STRUCTURAL';
  renderDpi: number;
  tolerancePct: number;
  diffReportHmac: string;
  status: 'QUEUED' | 'DIFFED' | 'CLEAN' | 'CHANGED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class PixelStructuralPdfDiffAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: PdfDiffRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/pdf-diff${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`PdfDiff list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: PdfDiffRecord[] }>;
  }
}
