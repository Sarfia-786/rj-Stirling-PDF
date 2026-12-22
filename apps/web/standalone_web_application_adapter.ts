/**
 * Strict typed client adapter for R43-F38 (Standalone Web Application).
 * Targets `/api/v2/rj_stirling_pdf/web-app` with Bearer auth, tenant binding,
 * Idempotency-Key deduplication, optimistic locking, and SSE streaming.
 */

export type ThemeMode = "LIGHT" | "DARK" | "SYSTEM";
export type WebAppStatus = "ACTIVE" | "MAINTENANCE" | "ARCHIVED";

export interface WebAppRecord {
  readonly id: string;
  readonly tenantId: string;
  readonly idempotencyKey: string;
  readonly appSlug: string;
  readonly customOrigin: string;
  readonly bundleVersion: string;
  readonly themeMode: ThemeMode;
  readonly cspPolicySha256: string;
  readonly enabledModules: readonly string[];
  readonly status: WebAppStatus;
  readonly payloadSha256: string;
  readonly version: number;
  readonly createdBy: string;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface CreateWebAppRequest {
  readonly appSlug: string;
  readonly customOrigin: string;
  readonly bundleVersion: string;
  readonly themeMode?: ThemeMode;
  readonly cspPolicy?: string;
  readonly enabledModules?: readonly string[];
  readonly status?: WebAppStatus;
}

export interface UpdateWebAppRequest {
  readonly customOrigin?: string;
  readonly bundleVersion?: string;
  readonly themeMode?: ThemeMode;
  readonly cspPolicy?: string;
  readonly enabledModules?: readonly string[];
  readonly status?: WebAppStatus;
  readonly expectedVersion?: number;
}

export interface ListWebAppsResponse {
  readonly tenantId: string;
  readonly count: number;
  readonly items: readonly WebAppRecord[];
}

export interface UsageEntry {
  readonly id: string;
  readonly tenantId: string;
  readonly webAppId: string | null;
  readonly operation: string;
  readonly actorId: string;
  readonly idempotencyKey: string | null;
  readonly httpStatus: number;
  readonly eventType: string;
  readonly correlationId: string;
  readonly createdAt: string;
}

export interface UsageSummaryResponse {
  readonly tenantId: string;
  readonly totalOperations: number;
  readonly countsByOperation: Readonly<Record<string, number>>;
  readonly countsByStatus: Readonly<Record<string, number>>;
  readonly recentEntries: readonly UsageEntry[];
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  readonly specversion: "1.0";
  readonly id: string;
  readonly source: string;
  readonly type: string;
  readonly time: string;
  readonly datacontenttype: string;
  readonly subject: string;
  readonly data: T;
}

export interface ApiErrorBody {
  readonly code: string;
  readonly message: string;
  readonly retryable: boolean;
  readonly correlationId: string;
  readonly timestamp: string;
}

export class StandaloneWebAppApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly retryable: boolean;
  readonly correlationId: string;

  constructor(status: number, body: ApiErrorBody) {
    super(body.message);
    this.name = "StandaloneWebAppApiError";
    this.status = status;
    this.code = body.code;
    this.retryable = body.retryable;
    this.correlationId = body.correlationId;
  }
}

export interface StandaloneWebAppClientConfig {
  readonly baseUrl?: string;
  readonly bearerToken: string;
  readonly tenantId: string;
  readonly fetchImpl?: typeof fetch;
}

const DEFAULT_BASE_PATH = "/api/v2/rj_stirling_pdf/web-app";

export class StandaloneWebAppAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken: string;
  private readonly tenantId: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: StandaloneWebAppClientConfig) {
    this.baseUrl = (config.baseUrl ?? "").replace(/\/+$/, "") + DEFAULT_BASE_PATH;
    this.bearerToken = config.bearerToken;
    this.tenantId = config.tenantId;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    return {
      Authorization: `Bearer ${this.bearerToken}`,
      "X-Tenant-Id": this.tenantId,
      Accept: "application/json",
      ...extra,
    };
  }

  private async handleResponse<T>(response: Response): Promise<T> {
    if (!response.ok) {
      const errorBody = (await response.json()) as ApiErrorBody;
      throw new StandaloneWebAppApiError(response.status, errorBody);
    }
    return (await response.json()) as T;
  }

  async createWebApp(
    idempotencyKey: string,
    payload: CreateWebAppRequest
  ): Promise<{ record: WebAppRecord; replayed: boolean; status: number }> {
    const response = await this.fetchImpl(this.baseUrl, {
      method: "POST",
      headers: this.buildHeaders({
        "Content-Type": "application/json",
        "Idempotency-Key": idempotencyKey,
      }),
      body: JSON.stringify(payload),
    });
    const record = await this.handleResponse<WebAppRecord>(response);
    return {
      record,
      replayed: response.headers.get("X-Idempotency-Replayed") === "true",
      status: response.status,
    };
  }

  async listWebApps(params?: {
    status?: WebAppStatus;
    limit?: number;
    offset?: number;
  }): Promise<ListWebAppsResponse> {
    const qs = new URLSearchParams();
    if (params?.status) qs.set("status", params.status);
    if (params?.limit !== undefined) qs.set("limit", String(params.limit));
    if (params?.offset !== undefined) qs.set("offset", String(params.offset));
    const url = qs.toString() ? `${this.baseUrl}?${qs.toString()}` : this.baseUrl;
    const response = await this.fetchImpl(url, {
      method: "GET",
      headers: this.buildHeaders(),
    });
    return this.handleResponse<ListWebAppsResponse>(response);
  }

  async getWebApp(id: string): Promise<WebAppRecord> {
    const response = await this.fetchImpl(`${this.baseUrl}/${encodeURIComponent(id)}`, {
      method: "GET",
      headers: this.buildHeaders(),
    });
    return this.handleResponse<WebAppRecord>(response);
  }

  async updateWebApp(
    id: string,
    expectedVersion: number,
    payload: UpdateWebAppRequest
  ): Promise<WebAppRecord> {
    const response = await this.fetchImpl(`${this.baseUrl}/${encodeURIComponent(id)}`, {
      method: "PATCH",
      headers: this.buildHeaders({
        "Content-Type": "application/json",
        "If-Match": `"${expectedVersion}"`,
      }),
      body: JSON.stringify({ ...payload, expectedVersion }),
    });
    return this.handleResponse<WebAppRecord>(response);
  }

  async deleteWebApp(id: string): Promise<void> {
    const response = await this.fetchImpl(`${this.baseUrl}/${encodeURIComponent(id)}`, {
      method: "DELETE",
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      const errorBody = (await response.json()) as ApiErrorBody;
      throw new StandaloneWebAppApiError(response.status, errorBody);
    }
  }

  async getUsageSummary(limit?: number): Promise<UsageSummaryResponse> {
    const url =
      limit !== undefined ? `${this.baseUrl}/usage?limit=${encodeURIComponent(limit)}` : `${this.baseUrl}/usage`;
    const response = await this.fetchImpl(url, {
      method: "GET",
      headers: this.buildHeaders(),
    });
    return this.handleResponse<UsageSummaryResponse>(response);
  }

  async subscribeEvents(
    onEvent: (event: CloudEventEnvelope) => void,
    signal?: AbortSignal
  ): Promise<void> {
    const response = await this.fetchImpl(`${this.baseUrl}/events`, {
      method: "GET",
      headers: this.buildHeaders({ Accept: "text/event-stream" }),
      signal,
    });
    if (!response.ok || !response.body) {
      const errorBody = (await response.json()) as ApiErrorBody;
      throw new StandaloneWebAppApiError(response.status, errorBody);
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const frames = buffer.split("\n\n");
      buffer = frames.pop() ?? "";
      for (const frame of frames) {
        const dataLine = frame
          .split("\n")
          .find((line) => line.startsWith("data:"));
        if (!dataLine) continue;
        const jsonText = dataLine.slice(5).trim();
        if (!jsonText) continue;
        onEvent(JSON.parse(jsonText) as CloudEventEnvelope);
      }
    }
  }
}
