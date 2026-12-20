/**
 * TypeScript client adapter for R43-F60 (MCP Server for Agentic PDF Ops).
 */

export type TransportMode = 'STDIO' | 'SSE_HTTP' | 'STREAMABLE_HTTP';

export type ToolStatus = 'ENABLED' | 'SANDBOX_ONLY' | 'DISABLED';

export interface CreateMcpToolRequest {
  toolName: string;
  transportMode: TransportMode;
  maxPagesPerCall: number;
  requireHumanApproval: boolean;
  idempotencyKey?: string;
}

export interface UpdateMcpToolRequest {
  toolName?: string;
  transportMode?: TransportMode;
  maxPagesPerCall?: number;
  requireHumanApproval?: boolean;
  status?: ToolStatus;
  version: number;
}

export interface McpToolRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  toolName: string;
  transportMode: TransportMode;
  maxPagesPerCall: number;
  requireHumanApproval: boolean;
  manifestHmac: string;
  status: ToolStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  mcpToolId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  maxPagesPerCall: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface ListResponse<T> {
  tenantId: string;
  count: number;
  items: T[];
}

export interface McpServerAdapterConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export const R60_PRIMARY_ROUTE =
  '/api/v2/rj_stirling_pdf/mcp-server-for-agentic-pdf-ops';
export const R60_ALIAS_ROUTE = '/api/v2/rj_stirling_pdf/mcp-server';

export class McpServerAgenticPdfOpsAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: McpServerAdapterConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, '');
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createTool(
    payload: CreateMcpToolRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ record: McpToolRecord; replayed: boolean; etag: string | null }> {
    const res = await this.fetchImpl(`${this.baseUrl}${R60_PRIMARY_ROUTE}`, {
      method: 'POST',
      headers: this.headers(idempotencyKey, correlationId, true),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`createTool failed with HTTP ${res.status}: ${await res.text()}`);
    }
    const record = (await res.json()) as McpToolRecord;
    return {
      record,
      replayed: res.headers.get('X-Idempotency-Replayed') === 'true',
      etag: res.headers.get('ETag'),
    };
  }

  async listTools(limit = 50, offset = 0): Promise<ListResponse<McpToolRecord>> {
    const url = `${this.baseUrl}${R60_PRIMARY_ROUTE}?limit=${encodeURIComponent(String(limit))}&offset=${encodeURIComponent(String(offset))}`;
    const res = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`listTools failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<McpToolRecord>;
  }

  async getTool(id: string): Promise<McpToolRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R60_PRIMARY_ROUTE}/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`getTool failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as McpToolRecord;
  }

  async updateTool(
    id: string,
    payload: UpdateMcpToolRequest,
    correlationId?: string,
  ): Promise<McpToolRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R60_PRIMARY_ROUTE}/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.headers(undefined, correlationId, true),
        body: JSON.stringify(payload),
      },
    );
    if (!res.ok) {
      throw new Error(`updateTool failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as McpToolRecord;
  }

  async deleteTool(id: string, correlationId?: string): Promise<void> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R60_PRIMARY_ROUTE}/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.headers(undefined, correlationId),
      },
    );
    if (!res.ok && res.status !== 204) {
      throw new Error(`deleteTool failed with HTTP ${res.status}: ${await res.text()}`);
    }
  }

  async listUsage(mcpToolId?: string, limit = 50): Promise<ListResponse<UsageLedgerRecord>> {
    const params = new URLSearchParams({ limit: String(limit) });
    if (mcpToolId) {
      params.set('mcpToolId', mcpToolId);
    }
    const res = await this.fetchImpl(
      `${this.baseUrl}${R60_PRIMARY_ROUTE}/usage?${params.toString()}`,
      {
        method: 'GET',
        headers: this.headers(),
      },
    );
    if (!res.ok) {
      throw new Error(`listUsage failed with HTTP ${res.status}: ${await res.text()}`);
    }
    return (await res.json()) as ListResponse<UsageLedgerRecord>;
  }

  private headers(
    idempotencyKey?: string,
    correlationId?: string,
    jsonBody = false,
  ): Record<string, string> {
    const h: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
    };
    if (jsonBody) {
      h['Content-Type'] = 'application/json';
    }
    if (idempotencyKey) {
      h['Idempotency-Key'] = idempotencyKey;
    }
    if (correlationId) {
      h['X-Correlation-Id'] = correlationId;
    }
    return h;
  }
}
