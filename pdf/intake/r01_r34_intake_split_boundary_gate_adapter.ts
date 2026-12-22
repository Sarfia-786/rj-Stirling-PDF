export interface IntakeGateRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  gateName: string;
  intakeChannel: 'EMAIL_INGEST' | 'S3_DROP' | 'API_UPLOAD' | 'WATCHED_FOLDER';
  boundaryStrategy: 'QR_SEPARATOR' | 'BLANK_PAGE' | 'NEURAL_HEADER' | 'FIXED_PAGE_COUNT';
  confidenceThresholdPct: number;
  maxSplitDocuments: number;
  quarantineOnLowConfidence: boolean;
  gatePolicyHmac: string;
  status: 'ACTIVE' | 'PAUSED' | 'QUARANTINED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class IntakeSplitBoundaryGateAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: IntakeGateRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/intake-split-gate${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`IntakeGate list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: IntakeGateRecord[] }>;
  }
}
