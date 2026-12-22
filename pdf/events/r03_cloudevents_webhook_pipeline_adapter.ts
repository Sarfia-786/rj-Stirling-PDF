export interface WebhookPipelineRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  subscriptionName: string;
  targetUrl: string;
  eventFilter: 'ALL' | 'JOB_COMPLETED' | 'JOB_FAILED' | 'POLICY_CHANGED';
  maxRetries: number;
  timeoutMs: number;
  signingSecretHmac: string;
  status: 'ACTIVE' | 'PAUSED' | 'DISABLED';
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export class CloudEventsWebhookPipelineAdapter {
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

  async list(status?: string): Promise<{ tenantId: string; count: number; items: WebhookPipelineRecord[] }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/webhook-pipeline${qs}`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`WebhookPipeline list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: WebhookPipelineRecord[] }>;
  }
}
