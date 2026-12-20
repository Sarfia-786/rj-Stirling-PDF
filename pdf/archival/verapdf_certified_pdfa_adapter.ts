export interface VeraPdfCertificationRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  documentName: string;
  pdfaProfile: 'PDFA_1B' | 'PDFA_2B' | 'PDFA_3B' | 'PDFA_4';
  iccColorProfile: 'SRGB_V4' | 'CMYK_FOGRA39' | 'GRAY_GAMMA22';
  embedFonts: boolean;
  xmpMetadataSha256: string;
  certificationHmac: string;
  status: 'PENDING' | 'CERTIFIED' | 'FAILED' | 'REVOKED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateCertificationPayload {
  documentName: string;
  pdfaProfile: 'PDFA_1B' | 'PDFA_2B' | 'PDFA_3B' | 'PDFA_4';
  iccColorProfile: 'SRGB_V4' | 'CMYK_FOGRA39' | 'GRAY_GAMMA22';
  embedFonts?: boolean;
  xmpMetadataSha256: string;
  status?: 'PENDING' | 'CERTIFIED' | 'FAILED' | 'REVOKED';
}

export interface UpdateCertificationPayload {
  expectedVersion: number;
  documentName?: string;
  pdfaProfile?: 'PDFA_1B' | 'PDFA_2B' | 'PDFA_3B' | 'PDFA_4';
  iccColorProfile?: 'SRGB_V4' | 'CMYK_FOGRA39' | 'GRAY_GAMMA22';
  embedFonts?: boolean;
  status?: 'PENDING' | 'CERTIFIED' | 'FAILED' | 'REVOKED';
}

export class VeraPdfCertificationAdapter {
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
    payload: CreateCertificationPayload,
    idempotencyKey: string,
  ): Promise<VeraPdfCertificationRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/verapdf-pdfa`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`VeraPDF create failed: ${res.status}`);
    return res.json() as Promise<VeraPdfCertificationRecord>;
  }

  async list(status?: string): Promise<{ tenantId: string; count: number; items: VeraPdfCertificationRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/verapdf-pdfa${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`VeraPDF list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: VeraPdfCertificationRecord[] }>;
  }

  async update(id: string, payload: UpdateCertificationPayload): Promise<VeraPdfCertificationRecord> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/verapdf-pdfa/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) throw new Error(`VeraPDF update failed: ${res.status}`);
    return res.json() as Promise<VeraPdfCertificationRecord>;
  }

  async remove(id: string): Promise<void> {
    const res = await fetch(
      `${this.baseUrl}/api/v2/rj_stirling_pdf/verapdf-pdfa/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(),
      },
    );
    if (!res.ok) throw new Error(`VeraPDF delete failed: ${res.status}`);
  }
}
