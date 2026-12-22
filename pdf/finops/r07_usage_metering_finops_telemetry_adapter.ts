export interface FinOpsMeterRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  budgetName: string;
  costCenter: string;
  meterDimension: 'PAGES_PROCESSED' | 'OCR_SECONDS' | 'STORAGE_GB_MONTH' | 'API_CALLS';
  monthlyQuotaUnits: number;
  alertThresholdPct: number;
  telemetryHmac: string;
  status: 'ACTIVE' | 'THROTTLED' | 'EXCEEDED' | 'ARCHIVED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class UsageMeteringFinOpsAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: FinOpsMeterRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/finops-telemetry${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`FinOpsTelemetry list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: FinOpsMeterRecord[] }>;
  }
}
