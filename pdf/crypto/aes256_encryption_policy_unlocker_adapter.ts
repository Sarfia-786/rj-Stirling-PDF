export interface AesPolicyRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  policyName: string;
  cipherSuite: 'AES_256_GCM' | 'AES_256_CBC_R6';
  allowPrint: boolean;
  allowCopy: boolean;
  allowModify: boolean;
  wrappedKeyEnvelope: string;
  policyHmac: string;
  status: 'LOCKED' | 'UNLOCKED' | 'REVOKED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class AesPolicyUnlockerAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: AesPolicyRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/aes-policy${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`AesPolicy list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: AesPolicyRecord[] }>;
  }
}
