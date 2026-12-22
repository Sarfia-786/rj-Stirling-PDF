export type PlatformTarget =
  | "MACOS_ARM64"
  | "MACOS_X64"
  | "WINDOWS_X64"
  | "LINUX_APPIMAGE"
  | "LINUX_DEB";

export type ReleaseChannel = "STABLE" | "BETA" | "CANARY";

export type ReleaseStatus = "PUBLISHED" | "STAGED" | "REVOKED";

export interface DesktopReleaseRecord {
  readonly id: string;
  readonly tenantId: string;
  readonly idempotencyKey: string;
  readonly platformTarget: PlatformTarget;
  readonly releaseChannel: ReleaseChannel;
  readonly semver: string;
  readonly minOsVersion: string;
  readonly artifactUrl: string;
  readonly artifactSha256: string;
  readonly signatureHmac: string;
  readonly status: ReleaseStatus;
  readonly payloadSha256: string;
  readonly version: number;
  readonly createdBy: string;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface CreateReleaseRequest {
  readonly platformTarget: PlatformTarget;
  readonly releaseChannel: ReleaseChannel;
  readonly semver: string;
  readonly minOsVersion: string;
  readonly artifactUrl: string;
  readonly artifactSha256: string;
  readonly status?: ReleaseStatus;
}

export interface UpdateReleaseRequest {
  readonly minOsVersion?: string;
  readonly artifactUrl?: string;
  readonly artifactSha256?: string;
  readonly status?: ReleaseStatus;
  readonly expectedVersion?: number;
}

export interface ListReleasesResponse {
  readonly tenantId: string;
  readonly count: number;
  readonly items: readonly DesktopReleaseRecord[];
}

export interface UsageEntry {
  readonly id: string;
  readonly tenantId: string;
  readonly releaseId: string | null;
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
  readonly totalEvents: number;
  readonly operationCounts: Readonly<Record<string, number>>;
  readonly recentEntries: readonly UsageEntry[];
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  readonly specversion: "1.0";
  readonly id: string;
  readonly source: string;
  readonly type: string;
  readonly subject: string;
  readonly time: string;
  readonly datacontenttype: string;
  readonly data: T;
}

export interface DesktopAdapterErrorBody {
  readonly code: string;
  readonly message: string;
  readonly retryable?: boolean;
  readonly correlationId?: string;
  readonly timestamp?: string;
}

export class DesktopAdapterError extends Error {
  readonly status: number;
  readonly code: string;
  readonly retryable: boolean;
  readonly correlationId?: string;

  constructor(status: number, body: DesktopAdapterErrorBody) {
    super(body.message || `Desktop API error (${status})`);
    this.name = "DesktopAdapterError";
    this.status = status;
    this.code = body.code || "UNKNOWN_ERROR";
    this.retryable = Boolean(body.retryable);
    this.correlationId = body.correlationId;
  }
}

export interface DesktopAdapterConfig {
  readonly baseUrl: string;
  readonly tenantId: string;
  readonly bearerToken: string;
  readonly fetchImpl?: typeof fetch;
}

export interface ListReleasesQuery {
  readonly status?: ReleaseStatus;
  readonly platformTarget?: PlatformTarget;
  readonly releaseChannel?: ReleaseChannel;
  readonly limit?: number;
  readonly offset?: number;
}

export const DESKTOP_APP_BASE_PATH = "/api/v2/rj_stirling_pdf/desktop-app";

export class StandaloneDesktopApplicationAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: DesktopAdapterConfig) {
    if (!config.baseUrl || !config.tenantId || !config.bearerToken) {
      throw new Error("baseUrl, tenantId, and bearerToken are required");
    }
    this.baseUrl = config.baseUrl.replace(/\/+$/, "");
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createRelease(
    request: CreateReleaseRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ release: DesktopReleaseRecord; replayed: boolean; status: number }> {
    const response = await this.fetchImpl(`${this.baseUrl}${DESKTOP_APP_BASE_PATH}`, {
      method: "POST",
      headers: this.buildHeaders({
        "Content-Type": "application/json",
        "Idempotency-Key": idempotencyKey,
        ...(correlationId ? { "X-Correlation-Id": correlationId } : {}),
      }),
      body: JSON.stringify(request),
    });
    const release = await this.parseJsonOrThrow<DesktopReleaseRecord>(response);
    return {
      release,
      replayed: response.headers.get("X-Idempotency-Replayed") === "true" || response.status === 200,
      status: response.status,
    };
  }

  async listReleases(
    query: ListReleasesQuery = {},
    correlationId?: string,
  ): Promise<ListReleasesResponse> {
    const params = new URLSearchParams();
    if (query.status) params.set("status", query.status);
    if (query.platformTarget) params.set("platformTarget", query.platformTarget);
    if (query.releaseChannel) params.set("releaseChannel", query.releaseChannel);
    if (query.limit !== undefined) params.set("limit", String(query.limit));
    if (query.offset !== undefined) params.set("offset", String(query.offset));
    const qs = params.toString();
    const url = `${this.baseUrl}${DESKTOP_APP_BASE_PATH}${qs ? `?${qs}` : ""}`;
    const response = await this.fetchImpl(url, {
      method: "GET",
      headers: this.buildHeaders(correlationId ? { "X-Correlation-Id": correlationId } : {}),
    });
    return this.parseJsonOrThrow<ListReleasesResponse>(response);
  }

  async getRelease(id: string, correlationId?: string): Promise<DesktopReleaseRecord> {
    const response = await this.fetchImpl(
      `${this.baseUrl}${DESKTOP_APP_BASE_PATH}/${encodeURIComponent(id)}`,
      {
        method: "GET",
        headers: this.buildHeaders(correlationId ? { "X-Correlation-Id": correlationId } : {}),
      },
    );
    return this.parseJsonOrThrow<DesktopReleaseRecord>(response);
  }

  async updateRelease(
    id: string,
    request: UpdateReleaseRequest,
    ifMatchVersion?: number,
    correlationId?: string,
  ): Promise<DesktopReleaseRecord> {
    const extra: Record<string, string> = { "Content-Type": "application/json" };
    if (ifMatchVersion !== undefined) {
      extra["If-Match"] = `"${ifMatchVersion}"`;
    }
    if (correlationId) {
      extra["X-Correlation-Id"] = correlationId;
    }
    const response = await this.fetchImpl(
      `${this.baseUrl}${DESKTOP_APP_BASE_PATH}/${encodeURIComponent(id)}`,
      {
        method: "PATCH",
        headers: this.buildHeaders(extra),
        body: JSON.stringify(request),
      },
    );
    return this.parseJsonOrThrow<DesktopReleaseRecord>(response);
  }

  async deleteRelease(id: string, correlationId?: string): Promise<void> {
    const response = await this.fetchImpl(
      `${this.baseUrl}${DESKTOP_APP_BASE_PATH}/${encodeURIComponent(id)}`,
      {
        method: "DELETE",
        headers: this.buildHeaders(correlationId ? { "X-Correlation-Id": correlationId } : {}),
      },
    );
    if (!response.ok) {
      await this.throwResponseError(response);
    }
  }

  async getUsageSummary(limit = 50, correlationId?: string): Promise<UsageSummaryResponse> {
    const response = await this.fetchImpl(
      `${this.baseUrl}${DESKTOP_APP_BASE_PATH}/usage?limit=${encodeURIComponent(String(limit))}`,
      {
        method: "GET",
        headers: this.buildHeaders(correlationId ? { "X-Correlation-Id": correlationId } : {}),
      },
    );
    return this.parseJsonOrThrow<UsageSummaryResponse>(response);
  }

  async subscribeEvents(
    onEvent: (event: CloudEventEnvelope) => void,
    signal?: AbortSignal,
  ): Promise<void> {
    const response = await this.fetchImpl(`${this.baseUrl}${DESKTOP_APP_BASE_PATH}/events`, {
      method: "GET",
      headers: this.buildHeaders({ Accept: "text/event-stream" }),
      signal,
    });
    if (!response.ok) {
      await this.throwResponseError(response);
    }
    if (!response.body) {
      return;
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        let boundary = buffer.indexOf("\n\n");
        while (boundary !== -1) {
          const rawChunk = buffer.slice(0, boundary);
          buffer = buffer.slice(boundary + 2);
          const dataLines = rawChunk
            .split("\n")
            .filter((line) => line.startsWith("data:"))
            .map((line) => line.slice(5).trim());
          if (dataLines.length > 0) {
            onEvent(JSON.parse(dataLines.join("\n")) as CloudEventEnvelope);
          }
          boundary = buffer.indexOf("\n\n");
        }
      }
    } finally {
      reader.releaseLock();
    }
  }

  private buildHeaders(extra: Record<string, string>): Record<string, string> {
    return {
      Authorization: `Bearer ${this.bearerToken}`,
      "X-Tenant-Id": this.tenantId,
      "Cache-Control": "no-store",
      ...extra,
    };
  }

  private async parseJsonOrThrow<T>(response: Response): Promise<T> {
    if (!response.ok) {
      await this.throwResponseError(response);
    }
    return (await response.json()) as T;
  }

  private async throwResponseError(response: Response): Promise<never> {
    let body: DesktopAdapterErrorBody;
    try {
      body = (await response.json()) as DesktopAdapterErrorBody;
    } catch {
      body = { code: "HTTP_ERROR", message: response.statusText || "Request failed" };
    }
    throw new DesktopAdapterError(response.status, body);
  }
}
