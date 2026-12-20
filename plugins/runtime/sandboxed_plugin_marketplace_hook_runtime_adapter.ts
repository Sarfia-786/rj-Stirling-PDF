/**
 * R43-F32: Sandboxed Plugin & Marketplace Hook Runtime TypeScript Adapter.
 *
 * Provides deterministic SHA-256 manifest signing, permission allowlist validation,
 * sandbox guardrail checks, idempotent manifest lifecycle calls, usage ledger queries,
 * and tenant-scoped CloudEvents 1.0 SSE streaming.
 */

export const CANONICAL_PLUGIN_RUNTIME_BASE_PATH =
  '/api/v2/rj_stirling_pdf/sandboxed-plugin-marketplace-hook-runtime';

export const ALIAS_PLUGIN_RUNTIME_BASE_PATH =
  '/api/v2/rj_stirling_pdf/plugin-runtime';

export const CLOUD_EVENT_TYPE =
  'com.signet.r43.sandboxed_plugin_marketplace_hook_runtime.v1';

export const ALLOWED_PLUGIN_PERMISSIONS = [
  'pdf.read',
  'pdf.write',
  'ocr.run',
  'webhook.emit',
] as const;

export type AllowedPluginPermission =
  (typeof ALLOWED_PLUGIN_PERMISSIONS)[number];

export const SANDBOX_LIMITS = {
  minMemoryMb: 16,
  maxMemoryMb: 512,
  defaultMemoryMb: 128,
  minTimeoutMs: 100,
  maxTimeoutMs: 30_000,
  defaultTimeoutMs: 5_000,
} as const;

export interface CreatePluginManifestPayload {
  idempotencyKey?: string;
  pluginSlug: string;
  pluginVersion: string;
  hookEvent: string;
  permissions: AllowedPluginPermission[];
  signatureSha256?: string;
  sandboxMemoryMb?: number;
  sandboxTimeoutMs?: number;
  enabled?: boolean;
}

export interface UpdatePluginManifestPayload {
  pluginVersion?: string;
  hookEvent?: string;
  permissions?: AllowedPluginPermission[];
  signatureSha256?: string;
  sandboxMemoryMb?: number;
  sandboxTimeoutMs?: number;
  enabled?: boolean;
  status?: 'ACTIVE' | 'SUSPENDED' | 'DEPRECATED';
  version: number;
}

export interface PluginManifestRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  pluginSlug: string;
  pluginVersion: string;
  hookEvent: string;
  permissions: AllowedPluginPermission[];
  signatureSha256: string;
  sandboxMemoryMb: number;
  sandboxTimeoutMs: number;
  enabled: boolean;
  status: string;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CloudEventEnvelope {
  specversion: '1.0';
  id: string;
  source: string;
  type: string;
  subject: string;
  time: string;
  datacontenttype: string;
  data: Record<string, unknown>;
}

export interface CreateManifestResponse {
  manifest: PluginManifestRecord;
  replayed: boolean;
  cloudEvent: CloudEventEnvelope;
}

export interface ListManifestsResponse {
  tenantId: string;
  count: number;
  items: PluginManifestRecord[];
}

export interface UpdateManifestResponse {
  manifest: PluginManifestRecord;
  cloudEvent: CloudEventEnvelope;
}

export interface DeleteManifestResponse {
  id: string;
  deleted: boolean;
  cloudEvent: CloudEventEnvelope;
}

export interface PluginUsageRecord {
  id: string;
  tenantId: string;
  manifestId: string | null;
  operation: string;
  actorId: string;
  units: number;
  statusCode: number;
  eventType: string;
  correlationId: string;
  recordedAt: string;
}

export interface PluginUsageSummary {
  tenantId: string;
  totalEvents: number;
  totalUnits: number;
  operationsByType: Record<string, number>;
  recentEntries: PluginUsageRecord[];
}

export interface PluginRuntimeAdapterConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken?: string;
  apiKey?: string;
  useAliasPath?: boolean;
  fetchImpl?: typeof fetch;
}

const ALLOWED_SET = new Set<string>(ALLOWED_PLUGIN_PERMISSIONS);

export function validatePluginManifestInput(input: {
  pluginSlug: string;
  pluginVersion: string;
  hookEvent: string;
  permissions: readonly string[];
  sandboxMemoryMb?: number;
  sandboxTimeoutMs?: number;
}): {
  normalizedPermissions: AllowedPluginPermission[];
  sandboxMemoryMb: number;
  sandboxTimeoutMs: number;
} {
  if (!input.pluginSlug || !input.pluginSlug.trim()) {
    throw new Error('pluginSlug is required');
  }
  if (!input.pluginVersion || !input.pluginVersion.trim()) {
    throw new Error('pluginVersion is required');
  }
  if (!input.hookEvent || !input.hookEvent.trim()) {
    throw new Error('hookEvent is required');
  }
  if (!Array.isArray(input.permissions) || input.permissions.length === 0) {
    throw new Error('At least one allowlisted permission is required');
  }

  const deduped = new Set<AllowedPluginPermission>();
  for (const raw of input.permissions) {
    const perm = String(raw).trim().toLowerCase();
    if (!ALLOWED_SET.has(perm)) {
      throw new Error(
        `Disallowed plugin permission '${raw}'. Allowed: ${ALLOWED_PLUGIN_PERMISSIONS.join(', ')}`
      );
    }
    deduped.add(perm as AllowedPluginPermission);
  }

  const memoryMb = input.sandboxMemoryMb ?? SANDBOX_LIMITS.defaultMemoryMb;
  if (
    memoryMb < SANDBOX_LIMITS.minMemoryMb ||
    memoryMb > SANDBOX_LIMITS.maxMemoryMb
  ) {
    throw new Error(
      `sandboxMemoryMb must be between ${SANDBOX_LIMITS.minMemoryMb} and ${SANDBOX_LIMITS.maxMemoryMb}`
    );
  }

  const timeoutMs = input.sandboxTimeoutMs ?? SANDBOX_LIMITS.defaultTimeoutMs;
  if (
    timeoutMs < SANDBOX_LIMITS.minTimeoutMs ||
    timeoutMs > SANDBOX_LIMITS.maxTimeoutMs
  ) {
    throw new Error(
      `sandboxTimeoutMs must be between ${SANDBOX_LIMITS.minTimeoutMs} and ${SANDBOX_LIMITS.maxTimeoutMs}`
    );
  }

  return {
    normalizedPermissions: Array.from(deduped).sort(),
    sandboxMemoryMb: memoryMb,
    sandboxTimeoutMs: timeoutMs,
  };
}

/**
 * Computes the canonical SHA-256 hex signature matching R32PluginService.computeManifestSignatureSha256.
 */
export async function computeManifestSignatureSha256(params: {
  pluginSlug: string;
  pluginVersion: string;
  hookEvent: string;
  permissions: readonly string[];
  sandboxMemoryMb: number;
  sandboxTimeoutMs: number;
}): Promise<string> {
  const sortedPerms = params.permissions
    .map((p) => p.trim().toLowerCase())
    .filter((p) => p.length > 0)
    .sort();
  const canonical = [
    params.pluginSlug.trim().toLowerCase(),
    params.pluginVersion.trim(),
    params.hookEvent.trim().toLowerCase(),
    sortedPerms.join(','),
    String(params.sandboxMemoryMb),
    String(params.sandboxTimeoutMs),
  ].join('|');

  const encoded = new TextEncoder().encode(canonical);
  const digest = await globalThis.crypto.subtle.digest('SHA-256', encoded);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

export class SandboxedPluginMarketplaceHookRuntimeAdapter {
  private readonly endpointBase: string;
  private readonly tenantId: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchFn: typeof fetch;

  constructor(config: PluginRuntimeAdapterConfig) {
    const trimmedBase = config.baseUrl.replace(/\/+$/, '');
    const routePath = config.useAliasPath
      ? ALIAS_PLUGIN_RUNTIME_BASE_PATH
      : CANONICAL_PLUGIN_RUNTIME_BASE_PATH;
    this.endpointBase = `${trimmedBase}${routePath}`;
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.apiKey = config.apiKey;
    this.fetchFn = config.fetchImpl ?? globalThis.fetch.bind(globalThis);
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      'X-Tenant-Id': this.tenantId,
      ...extra,
    };
    if (this.bearerToken) {
      headers['Authorization'] = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    return headers;
  }

  async createManifest(
    payload: CreatePluginManifestPayload,
    idempotencyKey?: string
  ): Promise<CreateManifestResponse> {
    const validated = validatePluginManifestInput(payload);
    const signatureSha256 =
      payload.signatureSha256 ??
      (await computeManifestSignatureSha256({
        pluginSlug: payload.pluginSlug,
        pluginVersion: payload.pluginVersion,
        hookEvent: payload.hookEvent,
        permissions: validated.normalizedPermissions,
        sandboxMemoryMb: validated.sandboxMemoryMb,
        sandboxTimeoutMs: validated.sandboxTimeoutMs,
      }));

    const extraHeaders: Record<string, string> = {};
    const resolvedKey = idempotencyKey ?? payload.idempotencyKey;
    if (resolvedKey) {
      extraHeaders['Idempotency-Key'] = resolvedKey;
    }

    const res = await this.fetchFn(this.endpointBase, {
      method: 'POST',
      headers: this.buildHeaders(extraHeaders),
      body: JSON.stringify({
        ...payload,
        permissions: validated.normalizedPermissions,
        sandboxMemoryMb: validated.sandboxMemoryMb,
        sandboxTimeoutMs: validated.sandboxTimeoutMs,
        signatureSha256,
      }),
    });
    return this.parseJsonResponse<CreateManifestResponse>(res);
  }

  async listManifests(filters?: {
    hookEvent?: string;
    enabled?: boolean;
    limit?: number;
  }): Promise<ListManifestsResponse> {
    const params = new URLSearchParams();
    if (filters?.hookEvent) {
      params.set('hookEvent', filters.hookEvent);
    }
    if (filters?.enabled !== undefined) {
      params.set('enabled', String(filters.enabled));
    }
    if (filters?.limit !== undefined) {
      params.set('limit', String(filters.limit));
    }
    const qs = params.toString();
    const url = qs ? `${this.endpointBase}?${qs}` : this.endpointBase;
    const res = await this.fetchFn(url, {
      method: 'GET',
      headers: this.buildHeaders(),
    });
    return this.parseJsonResponse<ListManifestsResponse>(res);
  }

  async getManifest(id: string): Promise<PluginManifestRecord> {
    const res = await this.fetchFn(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.buildHeaders(),
      }
    );
    return this.parseJsonResponse<PluginManifestRecord>(res);
  }

  async updateManifest(
    id: string,
    payload: UpdatePluginManifestPayload
  ): Promise<UpdateManifestResponse> {
    const res = await this.fetchFn(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.buildHeaders({
          'If-Match': `"${payload.version}"`,
        }),
        body: JSON.stringify(payload),
      }
    );
    return this.parseJsonResponse<UpdateManifestResponse>(res);
  }

  async deleteManifest(id: string): Promise<DeleteManifestResponse> {
    const res = await this.fetchFn(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.buildHeaders(),
      }
    );
    return this.parseJsonResponse<DeleteManifestResponse>(res);
  }

  async getUsage(limit = 25): Promise<PluginUsageSummary> {
    const res = await this.fetchFn(
      `${this.endpointBase}/usage?limit=${encodeURIComponent(String(limit))}`,
      {
        method: 'GET',
        headers: this.buildHeaders(),
      }
    );
    return this.parseJsonResponse<PluginUsageSummary>(res);
  }

  /**
   * Opens a tenant-scoped SSE stream for CloudEvents 1.0 updates using fetch streaming.
   */
  async subscribeStream(
    onEvent: (event: CloudEventEnvelope) => void,
    signal?: AbortSignal
  ): Promise<void> {
    const res = await this.fetchFn(`${this.endpointBase}/stream`, {
      method: 'GET',
      headers: this.buildHeaders({ Accept: 'text/event-stream' }),
      signal,
    });
    if (!res.ok || !res.body) {
      throw new Error(`Failed to open plugin runtime SSE stream: HTTP ${res.status}`);
    }
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    while (true) {
      const { value, done } = await reader.read();
      if (done) {
        break;
      }
      buffer += decoder.decode(value, { stream: true });
      const frames = buffer.split('\n\n');
      buffer = frames.pop() ?? '';
      for (const frame of frames) {
        const dataLines = frame
          .split('\n')
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).trim());
        if (dataLines.length === 0) {
          continue;
        }
        try {
          const parsed = JSON.parse(dataLines.join('\n')) as CloudEventEnvelope;
          if (parsed && parsed.specversion === '1.0' && parsed.type === CLOUD_EVENT_TYPE) {
            onEvent(parsed);
          }
        } catch {
          // Ignore non-CloudEvent keepalive or handshake frames
        }
      }
    }
  }

  private async parseJsonResponse<T>(res: Response): Promise<T> {
    const text = await res.text();
    const parsed = text ? JSON.parse(text) : {};
    if (!res.ok) {
      const message =
        typeof parsed?.message === 'string'
          ? parsed.message
          : `Request failed with HTTP ${res.status}`;
      const err = new Error(message) as Error & {
        status?: number;
        code?: string;
      };
      err.status = res.status;
      err.code = typeof parsed?.code === 'string' ? parsed.code : undefined;
      throw err;
    }
    return parsed as T;
  }
}
