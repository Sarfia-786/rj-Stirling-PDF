/**
 * R43-F68: TypeScript adapter for Font Subset, Embed & Outline Flattener API.
 */

export type FlattenStrategy = "SUBSET_EMBED" | "FULL_EMBED" | "OUTLINE_CURVES";

export type ProfileStatus = "DRAFT" | "PROCESSED" | "VERIFIED" | "ARCHIVED";

export interface FontFlatProfileRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  profileName: string;
  flattenStrategy: FlattenStrategy;
  subsetThresholdPct: number;
  preserveCjkCid: boolean;
  stripUnusedGlyphs: boolean;
  fontHmac: string;
  status: ProfileStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface FontFlatUsageRecord {
  id: string;
  tenantId: string;
  profileId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  subsetThresholdPct: number | null;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface CreateFontFlatProfileRequest {
  idempotencyKey: string;
  profileName: string;
  flattenStrategy?: FlattenStrategy;
  subsetThresholdPct?: number;
  preserveCjkCid?: boolean;
  stripUnusedGlyphs?: boolean;
}

export interface UpdateFontFlatProfileRequest {
  profileName?: string;
  flattenStrategy?: FlattenStrategy;
  subsetThresholdPct?: number;
  preserveCjkCid?: boolean;
  stripUnusedGlyphs?: boolean;
  status?: ProfileStatus;
  expectedVersion?: number;
}

export interface TransitionFontFlatProfileRequest {
  targetStatus: ProfileStatus;
  expectedVersion?: number;
}

export interface FontFlatOperationResult {
  profile: FontFlatProfileRecord;
  idempotentReplay: boolean;
  correlationId: string;
}

export interface FontFlatProfileListResponse {
  items: FontFlatProfileRecord[];
  count: number;
  correlationId: string;
}

export interface FontFlatUsageListResponse {
  profileId: string;
  items: FontFlatUsageRecord[];
  count: number;
  correlationId: string;
}

export interface FontFlatAdapterConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export const R68_CANONICAL_PATH =
  "/api/v2/rj_stirling_pdf/font-subset-embed-outline-flattener";
export const R68_ALIAS_PATH = "/api/v2/rj_stirling_pdf/font-flattener";

export class FontFlatAdapterError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly correlationId?: string;

  constructor(status: number, code: string, message: string, correlationId?: string) {
    super(message);
    this.name = "FontFlatAdapterError";
    this.status = status;
    this.code = code;
    this.correlationId = correlationId;
  }
}

export class FontSubsetEmbedOutlineFlattenerAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: FontFlatAdapterConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, "");
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.apiKey = config.apiKey;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createProfile(
    payload: CreateFontFlatProfileRequest,
    correlationId?: string,
  ): Promise<FontFlatOperationResult> {
    return this.request<FontFlatOperationResult>("", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Idempotency-Key": payload.idempotencyKey,
        ...(correlationId ? { "X-Correlation-Id": correlationId } : {}),
      },
      body: JSON.stringify(payload),
    });
  }

  async listProfiles(params?: {
    status?: ProfileStatus;
    strategy?: FlattenStrategy;
    limit?: number;
  }): Promise<FontFlatProfileListResponse> {
    const query = new URLSearchParams();
    if (params?.status) query.set("status", params.status);
    if (params?.strategy) query.set("strategy", params.strategy);
    if (params?.limit !== undefined) query.set("limit", String(params.limit));
    const suffix = query.toString() ? `?${query.toString()}` : "";
    return this.request<FontFlatProfileListResponse>(suffix, { method: "GET" });
  }

  async getProfile(profileId: string): Promise<FontFlatProfileRecord> {
    return this.request<FontFlatProfileRecord>(
      `/${encodeURIComponent(profileId)}`,
      { method: "GET" },
    );
  }

  async updateProfile(
    profileId: string,
    payload: UpdateFontFlatProfileRequest,
  ): Promise<FontFlatProfileRecord> {
    return this.request<FontFlatProfileRecord>(
      `/${encodeURIComponent(profileId)}`,
      {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      },
    );
  }

  async transitionStatus(
    profileId: string,
    payload: TransitionFontFlatProfileRequest,
  ): Promise<FontFlatProfileRecord> {
    return this.request<FontFlatProfileRecord>(
      `/${encodeURIComponent(profileId)}/transition`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      },
    );
  }

  async listUsage(
    profileId: string,
    limit?: number,
  ): Promise<FontFlatUsageListResponse> {
    const query = limit !== undefined ? `?limit=${encodeURIComponent(String(limit))}` : "";
    return this.request<FontFlatUsageListResponse>(
      `/${encodeURIComponent(profileId)}/usage${query}`,
      { method: "GET" },
    );
  }

  async deleteProfile(profileId: string): Promise<void> {
    await this.request<void>(`/${encodeURIComponent(profileId)}`, {
      method: "DELETE",
    });
  }

  private async request<T>(path: string, init: RequestInit): Promise<T> {
    const headers: Record<string, string> = {
      Accept: "application/json",
      "X-Tenant-Id": this.tenantId,
      ...(init.headers as Record<string, string> | undefined),
    };
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers["X-API-Key"] = this.apiKey;
    }

    const response = await this.fetchImpl(
      `${this.baseUrl}${R68_CANONICAL_PATH}${path}`,
      {
        ...init,
        headers,
      },
    );

    if (!response.ok) {
      let code = `HTTP_${response.status}`;
      let message = response.statusText || "Request failed";
      let corrId: string | undefined;
      try {
        const err = (await response.json()) as {
          code?: string;
          message?: string;
          correlationId?: string;
        };
        if (err.code) code = err.code;
        if (err.message) message = err.message;
        if (err.correlationId) corrId = err.correlationId;
      } catch {
        // Ignore non-JSON error payloads.
      }
      throw new FontFlatAdapterError(response.status, code, message, corrId);
    }

    if (response.status === 204) {
      return undefined as T;
    }
    return (await response.json()) as T;
  }
}
