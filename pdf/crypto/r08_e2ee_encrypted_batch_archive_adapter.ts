export interface E2eeArchiveRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  archiveName: string;
  cipherSuite: 'AES_256_GCM' | 'CHACHA20_POLY1305';
  kdfAlgorithm: 'PBKDF2_SHA256' | 'HKDF_SHA256';
  itemCount: number;
  retentionDays: number;
  archiveHmac: string;
  status: 'STAGING' | 'SEALED' | 'EXPIRED' | 'SHREDDED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class E2eeEncryptedBatchArchiveAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: E2eeArchiveRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/e2ee-batch-archive${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`E2eeBatchArchive list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: E2eeArchiveRecord[] }>;
  }
}
