/**
 * TypeScript adapter for R43-F77: Custom Stamp, QR & Seal Library.
 * Supports both primary and alias backend routes under /api/v2/rj_stirling_pdf.
 */

export type StampQrAssetType =
  | 'RUBBER_STAMP'
  | 'QR_CODE'
  | 'CORPORATE_SEAL'
  | 'WATERMARK';

export type StampQrAssetStatus =
  | 'DRAFT'
  | 'APPROVED'
  | 'DEPRECATED'
  | 'REVOKED';

export interface StampQrAssetRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  assetName: string;
  assetType: StampQrAssetType;
  payloadTemplate: string;
  opacityPercent: number;
  includeTimestamp: boolean;
  sealHmac: string;
  status: StampQrAssetStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateStampQrAssetRequest {
  id?: string;
  assetName: string;
  assetType: StampQrAssetType;
  payloadTemplate: string;
  opacityPercent?: number;
  includeTimestamp?: boolean;
  status?: StampQrAssetStatus;
}

export interface UpdateStampQrAssetRequest {
  expectedVersion: number;
  assetName?: string;
  payloadTemplate?: string;
  opacityPercent?: number;
  includeTimestamp?: boolean;
  status?: StampQrAssetStatus;
}

export interface VerifySealResponse {
  assetId: string;
  tenantId: string;
  valid: boolean;
  computedSealHmac: string;
  expectedSealHmac: string;
  verifiedAt: string;
}

export interface UsageEventRecord {
  id: string;
  tenantId: string;
  assetId: string;
  operation: string;
  actorId: string;
  idempotencyKey?: string;
  opacityPercent: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface UsageSummaryResponse {
  tenantId: string;
  totalOperations: number;
  averageOpacityPercent: number;
  recentEvents: UsageEventRecord[];
}

export interface ListStampQrAssetsResponse {
  tenantId: string;
  count: number;
  items: StampQrAssetRecord[];
}

export interface StampQrAdapterOptions {
  baseUrl?: string;
  routePrefix?:
    | '/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library'
    | '/api/v2/rj_stirling_pdf/stamp-qr-library';
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export class CustomStampQrSealLibraryAdapter {
  private readonly baseUrl: string;
  private readonly routePrefix: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: StampQrAdapterOptions) {
    this.baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    this.routePrefix =
      options.routePrefix ?? '/api/v2/rj_stirling_pdf/custom-stamp-qr-seal-library';
    this.tenantId = options.tenantId;
    this.bearerToken = options.bearerToken;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private headers(extra?: Record<string, string>): Record<string, string> {
    return {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      'Content-Type': 'application/json',
      ...extra,
    };
  }

  private url(path = ''): string {
    return `${this.baseUrl}${this.routePrefix}${path}`;
  }

  async createAsset(
    request: CreateStampQrAssetRequest,
    idempotencyKey?: string,
  ): Promise<{ asset: StampQrAssetRecord; replayed: boolean }> {
    const extraHeaders = idempotencyKey
      ? { 'Idempotency-Key': idempotencyKey }
      : undefined;
    const res = await this.fetchImpl(this.url(), {
      method: 'POST',
      headers: this.headers(extraHeaders),
      body: JSON.stringify(request),
    });
    if (!res.ok) {
      throw new Error(`createAsset failed with HTTP ${res.status}`);
    }
    const asset = (await res.json()) as StampQrAssetRecord;
    const replayed = res.headers.get('X-Idempotency-Replayed') === 'true';
    return { asset, replayed };
  }

  async listAssets(params?: {
    status?: StampQrAssetStatus;
    assetType?: StampQrAssetType;
    limit?: number;
    offset?: number;
  }): Promise<ListStampQrAssetsResponse> {
    const query = new URLSearchParams();
    if (params?.status) query.set('status', params.status);
    if (params?.assetType) query.set('assetType', params.assetType);
    if (params?.limit !== undefined) query.set('limit', String(params.limit));
    if (params?.offset !== undefined) query.set('offset', String(params.offset));
    const qs = query.toString();
    const res = await this.fetchImpl(this.url(qs ? `?${qs}` : ''), {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`listAssets failed with HTTP ${res.status}`);
    }
    return (await res.json()) as ListStampQrAssetsResponse;
  }

  async getAsset(id: string): Promise<StampQrAssetRecord> {
    const res = await this.fetchImpl(this.url(`/${encodeURIComponent(id)}`), {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`getAsset failed with HTTP ${res.status}`);
    }
    return (await res.json()) as StampQrAssetRecord;
  }

  async updateAsset(
    id: string,
    request: UpdateStampQrAssetRequest,
  ): Promise<StampQrAssetRecord> {
    const res = await this.fetchImpl(this.url(`/${encodeURIComponent(id)}`), {
      method: 'PATCH',
      headers: this.headers(),
      body: JSON.stringify(request),
    });
    if (!res.ok) {
      throw new Error(`updateAsset failed with HTTP ${res.status}`);
    }
    return (await res.json()) as StampQrAssetRecord;
  }

  async deleteAsset(id: string): Promise<void> {
    const res = await this.fetchImpl(this.url(`/${encodeURIComponent(id)}`), {
      method: 'DELETE',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`deleteAsset failed with HTTP ${res.status}`);
    }
  }

  async verifySeal(
    id: string,
    sealHmac?: string,
  ): Promise<VerifySealResponse> {
    const res = await this.fetchImpl(
      this.url(`/${encodeURIComponent(id)}/verify-seal`),
      {
        method: 'POST',
        headers: this.headers(),
        body: JSON.stringify(sealHmac ? { sealHmac } : {}),
      },
    );
    if (!res.ok) {
      throw new Error(`verifySeal failed with HTTP ${res.status}`);
    }
    return (await res.json()) as VerifySealResponse;
  }

  async getUsage(limit?: number): Promise<UsageSummaryResponse> {
    const qs = limit !== undefined ? `?limit=${encodeURIComponent(String(limit))}` : '';
    const res = await this.fetchImpl(this.url(`/usage${qs}`), {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`getUsage failed with HTTP ${res.status}`);
    }
    return (await res.json()) as UsageSummaryResponse;
  }
}
