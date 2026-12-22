export type SourceVendor =
  | "ADOBE_ACROBAT"
  | "FOXIT_EDITOR"
  | "NITRO_PDF"
  | "BLUEBEAM";

export type MigrationStatus = "DRAFT" | "VALIDATED" | "MIGRATED" | "FAILED";

export interface CreateActionMigrationRequest {
  idempotencyKey: string;
  migrationName: string;
  sourceVendor: SourceVendor;
  stepCount: number;
  dryRunMode?: boolean;
  preserveMetadata?: boolean;
  actionsPayload?: Record<string, unknown>;
}

export interface UpdateActionMigrationStatusRequest {
  targetStatus: MigrationStatus;
  expectedVersion: number;
}

export interface ActionMigrationResponse {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  migrationName: string;
  sourceVendor: SourceVendor;
  stepCount: number;
  dryRunMode: boolean;
  preserveMetadata: boolean;
  migrationHmac: string;
  status: MigrationStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
  correlationId: string;
  replayed: boolean;
}

export interface ActionMigrationUsageRecord {
  id: string;
  tenantId: string;
  migrationId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  stepCount: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface ActionMigratorAdapterOptions {
  baseUrl: string;
  tenantId: string;
  actorId?: string;
  authToken?: string;
  useAliasRoute?: boolean;
  fetchImpl?: typeof fetch;
}

const CANONICAL_PATH =
  "/api/v2/rj_stirling_pdf/one-click-adobe-foxit-action-migrator";
const ALIAS_PATH = "/api/v2/rj_stirling_pdf/action-migrator";

export class OneClickAdobeFoxitActionMigratorAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly actorId?: string;
  private readonly authToken?: string;
  private readonly routePath: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: ActionMigratorAdapterOptions) {
    this.baseUrl = options.baseUrl.replace(/\/+$/, "");
    this.tenantId = options.tenantId;
    this.actorId = options.actorId;
    this.authToken = options.authToken;
    this.routePath = options.useAliasRoute ? ALIAS_PATH : CANONICAL_PATH;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private buildHeaders(correlationId?: string): Record<string, string> {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      "X-Tenant-Id": this.tenantId,
    };
    if (this.actorId) {
      headers["X-Actor-Id"] = this.actorId;
    }
    if (this.authToken) {
      headers["Authorization"] = `Bearer ${this.authToken}`;
    }
    if (correlationId) {
      headers["X-Correlation-Id"] = correlationId;
    }
    return headers;
  }

  private async request<T>(
    path: string,
    init: RequestInit,
    correlationId?: string
  ): Promise<T> {
    const response = await this.fetchImpl(`${this.baseUrl}${path}`, {
      ...init,
      headers: {
        ...this.buildHeaders(correlationId),
        ...(init.headers as Record<string, string> | undefined),
      },
    });
    if (!response.ok) {
      const errorText = await response.text();
      throw new Error(
        `ActionMigrator API error ${response.status}: ${errorText}`
      );
    }
    if (response.status === 204) {
      return undefined as T;
    }
    return (await response.json()) as T;
  }

  async createMigration(
    payload: CreateActionMigrationRequest,
    correlationId?: string
  ): Promise<ActionMigrationResponse> {
    return this.request<ActionMigrationResponse>(
      this.routePath,
      {
        method: "POST",
        body: JSON.stringify(payload),
      },
      correlationId
    );
  }

  async getMigration(
    id: string,
    correlationId?: string
  ): Promise<ActionMigrationResponse> {
    return this.request<ActionMigrationResponse>(
      `${this.routePath}/${encodeURIComponent(id)}`,
      { method: "GET" },
      correlationId
    );
  }

  async listMigrations(
    params?: { status?: MigrationStatus; limit?: number },
    correlationId?: string
  ): Promise<ActionMigrationResponse[]> {
    const query = new URLSearchParams();
    if (params?.status) {
      query.set("status", params.status);
    }
    if (params?.limit !== undefined) {
      query.set("limit", String(params.limit));
    }
    const suffix = query.toString() ? `?${query.toString()}` : "";
    return this.request<ActionMigrationResponse[]>(
      `${this.routePath}${suffix}`,
      { method: "GET" },
      correlationId
    );
  }

  async transitionStatus(
    id: string,
    payload: UpdateActionMigrationStatusRequest,
    correlationId?: string
  ): Promise<ActionMigrationResponse> {
    return this.request<ActionMigrationResponse>(
      `${this.routePath}/${encodeURIComponent(id)}/status`,
      {
        method: "PATCH",
        body: JSON.stringify(payload),
      },
      correlationId
    );
  }

  async deleteMigration(id: string, correlationId?: string): Promise<void> {
    return this.request<void>(
      `${this.routePath}/${encodeURIComponent(id)}`,
      { method: "DELETE" },
      correlationId
    );
  }

  async listUsage(
    id: string,
    limit?: number,
    correlationId?: string
  ): Promise<ActionMigrationUsageRecord[]> {
    const suffix = limit !== undefined ? `?limit=${limit}` : "";
    return this.request<ActionMigrationUsageRecord[]>(
      `${this.routePath}/${encodeURIComponent(id)}/usage${suffix}`,
      { method: "GET" },
      correlationId
    );
  }
}
