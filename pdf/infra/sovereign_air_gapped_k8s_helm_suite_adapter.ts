/**
 * TypeScript client adapter for R43-F73 (Sovereign Air-Gapped K8s Helm Suite).
 */

export type HelmReleaseStatus = "DRAFT" | "RENDERED" | "VERIFIED" | "DEPLOYED";

export interface CreateHelmReleaseRequest {
  releaseName: string;
  k8sNamespace: string;
  registryMirrorUri: string;
  replicaCount: number;
  fipsStrictMode?: boolean;
  egressDenyAll?: boolean;
  status?: HelmReleaseStatus;
}

export interface UpdateHelmReleaseRequest {
  releaseName?: string;
  k8sNamespace?: string;
  registryMirrorUri?: string;
  replicaCount?: number;
  fipsStrictMode?: boolean;
  egressDenyAll?: boolean;
  status?: HelmReleaseStatus;
  expectedVersion?: number;
}

export interface HelmReleaseRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  releaseName: string;
  k8sNamespace: string;
  registryMirrorUri: string;
  replicaCount: number;
  fipsStrictMode: boolean;
  egressDenyAll: boolean;
  manifestHmac: string;
  status: HelmReleaseStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface HelmReleaseListResponse {
  tenantId: string;
  count: number;
  items: HelmReleaseRecord[];
}

export interface UsageEventRecord {
  id: string;
  tenantId: string;
  releaseId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string;
  replicaCount: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface UsageSummaryResponse {
  tenantId: string;
  totalOperations: number;
  totalReplicasRequested: number;
  events: UsageEventRecord[];
}

export interface AdapterAuthConfig {
  baseUrl: string;
  bearerToken?: string;
  apiKey?: string;
  tenantId?: string;
  fetchImpl?: typeof fetch;
}

const PRIMARY_PATH = "/api/v2/rj_stirling_pdf/sovereign-air-gapped-k8s-helm-suite";

export class SovereignAirGappedK8sHelmSuiteAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly tenantId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: AdapterAuthConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, "");
    this.bearerToken = config.bearerToken;
    this.apiKey = config.apiKey;
    this.tenantId = config.tenantId;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: "application/json",
      ...extra,
    };
    if (this.bearerToken) {
      headers["Authorization"] = `Bearer ${this.bearerToken}`;
    }
    if (this.apiKey) {
      headers["X-API-Key"] = this.apiKey;
    }
    if (this.tenantId) {
      headers["X-Tenant-Id"] = this.tenantId;
    }
    return headers;
  }

  private async requestJson<T>(path: string, init: RequestInit): Promise<T> {
    const res = await this.fetchImpl(`${this.baseUrl}${path}`, init);
    if (!res.ok) {
      const errorText = await res.text();
      throw new Error(`R73 Airgap K8s Helm API failed (${res.status}): ${errorText}`);
    }
    return (await res.json()) as T;
  }

  async createRelease(
    payload: CreateHelmReleaseRequest,
    idempotencyKey?: string,
  ): Promise<HelmReleaseRecord> {
    const extra: Record<string, string> = { "Content-Type": "application/json" };
    if (idempotencyKey) {
      extra["Idempotency-Key"] = idempotencyKey;
    }
    return this.requestJson<HelmReleaseRecord>(PRIMARY_PATH, {
      method: "POST",
      headers: this.buildHeaders(extra),
      body: JSON.stringify(payload),
    });
  }

  async listReleases(params?: {
    status?: HelmReleaseStatus;
    limit?: number;
    offset?: number;
  }): Promise<HelmReleaseListResponse> {
    const qs = new URLSearchParams();
    if (params?.status) qs.set("status", params.status);
    if (params?.limit !== undefined) qs.set("limit", String(params.limit));
    if (params?.offset !== undefined) qs.set("offset", String(params.offset));
    const query = qs.toString();
    return this.requestJson<HelmReleaseListResponse>(
      `${PRIMARY_PATH}${query ? `?${query}` : ""}`,
      {
        method: "GET",
        headers: this.buildHeaders(),
      },
    );
  }

  async getRelease(id: string): Promise<HelmReleaseRecord> {
    return this.requestJson<HelmReleaseRecord>(`${PRIMARY_PATH}/${encodeURIComponent(id)}`, {
      method: "GET",
      headers: this.buildHeaders(),
    });
  }

  async updateRelease(
    id: string,
    payload: UpdateHelmReleaseRequest,
  ): Promise<HelmReleaseRecord> {
    return this.requestJson<HelmReleaseRecord>(`${PRIMARY_PATH}/${encodeURIComponent(id)}`, {
      method: "PATCH",
      headers: this.buildHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify(payload),
    });
  }

  async deleteRelease(id: string): Promise<void> {
    const res = await this.fetchImpl(`${this.baseUrl}${PRIMARY_PATH}/${encodeURIComponent(id)}`, {
      method: "DELETE",
      headers: this.buildHeaders(),
    });
    if (!res.ok) {
      const errorText = await res.text();
      throw new Error(`R73 Airgap K8s Helm DELETE failed (${res.status}): ${errorText}`);
    }
  }

  async getUsage(limit?: number): Promise<UsageSummaryResponse> {
    const query = limit !== undefined ? `?limit=${encodeURIComponent(String(limit))}` : "";
    return this.requestJson<UsageSummaryResponse>(`${PRIMARY_PATH}/usage${query}`, {
      method: "GET",
      headers: this.buildHeaders(),
    });
  }
}
