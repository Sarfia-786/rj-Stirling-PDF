export type WatchDaemonSourceType =
  | 'LOCAL_FOLDER'
  | 'S3_BUCKET'
  | 'CLOUDFLARE_R2'
  | 'GCS_BUCKET';

export type WatchDaemonStatus = 'ACTIVE' | 'PAUSED' | 'DRAINING';

export interface WatchDaemonRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  daemonName: string;
  sourceType: WatchDaemonSourceType;
  sourceUri: string;
  pollIntervalSec: number;
  maxBatchSize: number;
  deleteOnSuccess: boolean;
  daemonHmac: string;
  status: WatchDaemonStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateWatchDaemonRequest {
  daemonName: string;
  sourceType: WatchDaemonSourceType;
  sourceUri: string;
  pollIntervalSec: number;
  maxBatchSize: number;
  deleteOnSuccess?: boolean;
  idempotencyKey?: string;
}

export class WatchedFolderBatchDaemonAdapter {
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

  async create(
    payload: CreateWatchDaemonRequest,
    idempotencyKey: string,
  ): Promise<WatchDaemonRecord> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/watch-daemon`, {
      method: 'POST',
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) throw new Error(`WatchDaemon create failed: ${res.status}`);
    return res.json() as Promise<WatchDaemonRecord>;
  }

  async list(): Promise<{ tenantId: string; count: number; items: WatchDaemonRecord[] }> {
    const res = await fetch(`${this.baseUrl}/api/v2/rj_stirling_pdf/watch-daemon`, {
      headers: this.headers(),
    });
    if (!res.ok) throw new Error(`WatchDaemon list failed: ${res.status}`);
    return res.json() as Promise<{ tenantId: string; count: number; items: WatchDaemonRecord[] }>;
  }
}
