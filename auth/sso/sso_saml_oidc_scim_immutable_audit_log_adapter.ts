/**
 * R43-F27 Typed TypeScript Client & SSO/SCIM Contract Adapter
 * Endpoints:
 *   - /api/v2/rj_stirling_pdf/sso-saml-oidc-scim-immutable-audit-log
 *   - /api/v2/rj_stirling_pdf/sso-scim
 */

export type SsoProviderType = "SAML" | "OIDC";
export type SsoConnectionStatus = "ACTIVE" | "DISABLED" | "PENDING";
export type ScimRole =
  | "VIEWER"
  | "READER"
  | "USER"
  | "OPERATOR"
  | "EDITOR"
  | "ADMIN"
  | "OWNER";

export interface CreateSsoConnectionRequest {
  providerType: SsoProviderType;
  issuerUrl: string;
  clientId: string;
  scimEnabled?: boolean;
  roleMapping?: Record<string, ScimRole>;
}

export interface UpdateSsoConnectionRequest {
  issuerUrl?: string;
  clientId?: string;
  scimEnabled?: boolean;
  roleMapping?: Record<string, ScimRole>;
  status?: SsoConnectionStatus;
  expectedVersion: number;
}

export interface ScimProvisionRequest {
  externalId: string;
  email: string;
  displayName: string;
  role: ScimRole;
  active?: boolean;
}

export interface SsoConnectionRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  providerType: SsoProviderType;
  issuerUrl: string;
  clientId: string;
  scimEnabled: boolean;
  roleMapping: Record<string, string>;
  status: SsoConnectionStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface ScimUserRecord {
  id: string;
  tenantId: string;
  connectionId: string;
  externalId: string;
  email: string;
  displayName: string;
  role: ScimRole;
  active: boolean;
  provisionedAt: string;
}

export interface ImmutableAuditEntry {
  id: string;
  tenantId: string;
  sequenceNum: number;
  connectionId: string | null;
  action: string;
  actor: string;
  detailsJson: string;
  prevHash: string;
  entryHash: string;
  createdAt: string;
}

export interface AuditChainVerification {
  tenantId: string;
  valid: boolean;
  entryCount: number;
  headHash: string;
  failureReason: string | null;
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  specversion: "1.0";
  id: string;
  source: string;
  type: "com.signet.r43.sso_saml_oidc_scim_immutable_audit_log.v1";
  subject: string;
  time: string;
  datacontenttype: "application/json";
  data: T;
}

export interface CreateSsoResponse {
  connection: SsoConnectionRecord;
  replayed: boolean;
  correlationId: string;
}

export interface ListSsoResponse {
  items: SsoConnectionRecord[];
  count: number;
  tenantId: string;
  correlationId: string;
}

export interface ListAuditResponse {
  tenantId: string;
  entries: ImmutableAuditEntry[];
  count: number;
  correlationId: string;
}

export interface DeleteSsoResponse {
  deleted: boolean;
  id: string;
  auditLogPreserved: boolean;
  correlationId: string;
}

export interface ApiErrorPayload {
  code: string;
  message: string;
  retryable: boolean;
  correlationId: string;
  timestamp: string;
}

export class R27SsoApiError extends Error {
  readonly status: number;
  readonly payload: ApiErrorPayload;

  constructor(status: number, payload: ApiErrorPayload) {
    super(`${payload.code}: ${payload.message}`);
    this.name = "R27SsoApiError";
    this.status = status;
    this.payload = payload;
  }
}

export interface R27SsoClientConfig {
  baseUrl?: string;
  bearerToken: string;
  tenantId?: string;
  fetchImpl?: typeof fetch;
}

export const R27_SSO_PRIMARY_BASE_PATH =
  "/api/v2/rj_stirling_pdf/sso-saml-oidc-scim-immutable-audit-log";
export const R27_SSO_ALIAS_BASE_PATH = "/api/v2/rj_stirling_pdf/sso-scim";

export class R27SsoScimAuditAdapter {
  private readonly baseUrl: string;
  private readonly bearerToken: string;
  private readonly tenantId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: R27SsoClientConfig) {
    this.baseUrl = (config.baseUrl ?? R27_SSO_PRIMARY_BASE_PATH).replace(/\/+$/, "");
    this.bearerToken = config.bearerToken;
    this.tenantId = config.tenantId;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createConnection(
    request: CreateSsoConnectionRequest,
    idempotencyKey: string
  ): Promise<CreateSsoResponse> {
    return this.request<CreateSsoResponse>("", {
      method: "POST",
      headers: { "Idempotency-Key": idempotencyKey },
      body: JSON.stringify(request),
    });
  }

  async listConnections(): Promise<ListSsoResponse> {
    return this.request<ListSsoResponse>("", { method: "GET" });
  }

  async getConnection(id: string): Promise<SsoConnectionRecord> {
    return this.request<SsoConnectionRecord>(`/${encodeURIComponent(id)}`, {
      method: "GET",
    });
  }

  async updateConnection(
    id: string,
    request: UpdateSsoConnectionRequest
  ): Promise<SsoConnectionRecord> {
    return this.request<SsoConnectionRecord>(`/${encodeURIComponent(id)}`, {
      method: "PATCH",
      headers: { "If-Match": `"${request.expectedVersion}"` },
      body: JSON.stringify(request),
    });
  }

  async provisionScimUser(
    connectionId: string,
    request: ScimProvisionRequest
  ): Promise<ScimUserRecord> {
    return this.request<ScimUserRecord>(
      `/${encodeURIComponent(connectionId)}/scim/users`,
      {
        method: "POST",
        body: JSON.stringify(request),
      }
    );
  }

  async deleteConnection(id: string): Promise<DeleteSsoResponse> {
    return this.request<DeleteSsoResponse>(`/${encodeURIComponent(id)}`, {
      method: "DELETE",
    });
  }

  async listAuditLog(): Promise<ListAuditResponse> {
    return this.request<ListAuditResponse>("/audit", { method: "GET" });
  }

  async verifyAuditChain(): Promise<AuditChainVerification> {
    return this.request<AuditChainVerification>("/audit/verify", {
      method: "GET",
    });
  }

  getStreamUrl(): string {
    return `${this.baseUrl}/stream`;
  }

  private async request<T>(path: string, init: RequestInit): Promise<T> {
    const headers: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      Accept: "application/json",
      ...(init.body ? { "Content-Type": "application/json" } : {}),
      ...(this.tenantId ? { "X-Tenant-Id": this.tenantId } : {}),
      ...((init.headers as Record<string, string> | undefined) ?? {}),
    };

    const response = await this.fetchImpl(`${this.baseUrl}${path}`, {
      ...init,
      headers,
      cache: "no-store",
    });

    const data = (await response.json()) as unknown;
    if (!response.ok) {
      throw new R27SsoApiError(response.status, data as ApiErrorPayload);
    }
    return data as T;
  }
}
