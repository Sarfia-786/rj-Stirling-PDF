/**
 * TypeScript adapter for R43-F43: Browser WASM+OPFS Zero-Upload Mode (Part of #6).
 * Matches the backend REST + SSE contract at:
 *   - /api/v2/rj_stirling_pdf/browser-wasm-opfs-zero-upload-mode
 *   - /api/v2/rj_stirling_pdf/wasm-opfs
 */

export type WasmIsolationMode = 'COOP_COEP_STRICT' | 'SANDBOX_WORKER' | 'EPHEMERAL_RAM';
export type WasmOpfsPolicyStatus = 'ACTIVE' | 'PAUSED' | 'REVOKED';

export interface WasmOpfsPolicyRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  policyName: string;
  wasmModuleSha256: string;
  opfsQuotaMb: number;
  isolationMode: WasmIsolationMode;
  zeroUploadEnforced: boolean;
  allowedOps: string[];
  policyHmac: string;
  status: WasmOpfsPolicyStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateWasmOpfsPolicyRequest {
  idempotencyKey?: string;
  policyName: string;
  wasmModuleSha256: string;
  opfsQuotaMb: number;
  isolationMode: WasmIsolationMode;
  zeroUploadEnforced?: boolean;
  allowedOps: string[];
  status?: WasmOpfsPolicyStatus;
}

export interface UpdateWasmOpfsPolicyRequest {
  expectedVersion: number;
  policyName?: string;
  wasmModuleSha256?: string;
  opfsQuotaMb?: number;
  isolationMode?: WasmIsolationMode;
  zeroUploadEnforced?: boolean;
  allowedOps?: string[];
  status?: WasmOpfsPolicyStatus;
}

export interface WasmOpfsUsageEntry {
  id: string;
  tenantId: string;
  policyId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  opfsQuotaMb: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface WasmOpfsUsageSummary {
  tenantId: string;
  totalOperations: number;
  operationsByType: Record<string, number>;
  averageQuotaMb: number;
  recentEntries: WasmOpfsUsageEntry[];
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  specversion: string;
  id: string;
  source: string;
  type: string;
  subject: string;
  time: string;
  datacontenttype: string;
  tenantid: string;
  data: T;
}

export interface ZeroUploadCapabilityReport {
  wasmSupported: boolean;
  opfsSupported: boolean;
  crossOriginIsolated: boolean;
  zeroUploadReady: boolean;
}

export interface AdapterOptions {
  baseUrl?: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export const DEFAULT_WASM_OPFS_BASE_PATH =
  '/api/v2/rj_stirling_pdf/browser-wasm-opfs-zero-upload-mode';
export const ALIAS_WASM_OPFS_BASE_PATH = '/api/v2/rj_stirling_pdf/wasm-opfs';
export const WASM_OPFS_EVENT_TYPE = 'stirling.pdf.r43.f43.wasm_opfs_policy.changed';

export function detectZeroUploadCapabilities(): ZeroUploadCapabilityReport {
  const wasmSupported = typeof WebAssembly !== 'undefined' && typeof WebAssembly.instantiate === 'function';
  const nav = typeof navigator !== 'undefined' ? navigator : undefined;
  const opfsSupported = Boolean(nav?.storage && typeof nav.storage.getDirectory === 'function');
  const crossOriginIsolated =
    typeof globalThis !== 'undefined' && Boolean((globalThis as { crossOriginIsolated?: boolean }).crossOriginIsolated);
  return {
    wasmSupported,
    opfsSupported,
    crossOriginIsolated,
    zeroUploadReady: wasmSupported && opfsSupported && crossOriginIsolated,
  };
}

export class BrowserWasmOpfsZeroUploadAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: AdapterOptions) {
    this.baseUrl = (options.baseUrl ?? DEFAULT_WASM_OPFS_BASE_PATH).replace(/\/+$/, '');
    this.tenantId = options.tenantId;
    this.bearerToken = options.bearerToken;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private headers(extra?: Record<string, string>): Record<string, string> {
    return {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      Accept: 'application/json',
      ...extra,
    };
  }

  async createPolicy(
    request: CreateWasmOpfsPolicyRequest,
    idempotencyKey?: string,
  ): Promise<{ record: WasmOpfsPolicyRecord; replayed: boolean; etag: string | null }> {
    const key = idempotencyKey ?? request.idempotencyKey;
    const response = await this.fetchImpl(this.baseUrl, {
      method: 'POST',
      headers: this.headers({
        'Content-Type': 'application/json',
        ...(key ? { 'Idempotency-Key': key } : {}),
      }),
      body: JSON.stringify(request),
    });
    if (!response.ok) {
      throw new Error(`createPolicy failed with HTTP ${response.status}`);
    }
    const record = (await response.json()) as WasmOpfsPolicyRecord;
    return {
      record,
      replayed: response.headers.get('X-Idempotency-Replayed') === 'true',
      etag: response.headers.get('ETag'),
    };
  }

  async listPolicies(params?: {
    status?: WasmOpfsPolicyStatus;
    limit?: number;
    offset?: number;
  }): Promise<{ tenantId: string; count: number; items: WasmOpfsPolicyRecord[] }> {
    const query = new URLSearchParams();
    if (params?.status) query.set('status', params.status);
    if (params?.limit !== undefined) query.set('limit', String(params.limit));
    if (params?.offset !== undefined) query.set('offset', String(params.offset));
    const url = query.toString() ? `${this.baseUrl}?${query}` : this.baseUrl;
    const response = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!response.ok) {
      throw new Error(`listPolicies failed with HTTP ${response.status}`);
    }
    return (await response.json()) as {
      tenantId: string;
      count: number;
      items: WasmOpfsPolicyRecord[];
    };
  }

  async getPolicy(id: string): Promise<WasmOpfsPolicyRecord> {
    const response = await this.fetchImpl(`${this.baseUrl}/${encodeURIComponent(id)}`, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!response.ok) {
      throw new Error(`getPolicy failed with HTTP ${response.status}`);
    }
    return (await response.json()) as WasmOpfsPolicyRecord;
  }

  async updatePolicy(
    id: string,
    request: UpdateWasmOpfsPolicyRequest,
  ): Promise<WasmOpfsPolicyRecord> {
    const response = await this.fetchImpl(`${this.baseUrl}/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: this.headers({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(request),
    });
    if (!response.ok) {
      throw new Error(`updatePolicy failed with HTTP ${response.status}`);
    }
    return (await response.json()) as WasmOpfsPolicyRecord;
  }

  async deletePolicy(id: string): Promise<void> {
    const response = await this.fetchImpl(`${this.baseUrl}/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.headers(),
    });
    if (!response.ok) {
      throw new Error(`deletePolicy failed with HTTP ${response.status}`);
    }
  }

  async getUsage(limit?: number): Promise<WasmOpfsUsageSummary> {
    const url =
      limit !== undefined ? `${this.baseUrl}/usage?limit=${encodeURIComponent(String(limit))}` : `${this.baseUrl}/usage`;
    const response = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!response.ok) {
      throw new Error(`getUsage failed with HTTP ${response.status}`);
    }
    return (await response.json()) as WasmOpfsUsageSummary;
  }

  getEventStreamUrl(): string {
    return `${this.baseUrl}/events`;
  }
}
