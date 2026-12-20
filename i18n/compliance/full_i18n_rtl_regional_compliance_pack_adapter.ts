/**
 * R43-F33: Full i18n, RTL & Regional Compliance Pack TypeScript Adapter.
 *
 * Provides typed client bindings for `/api/v2/rj_stirling_pdf/full-i18n-rtl-regional-compliance-pack`
 * (and its alias `/api/v2/rj_stirling_pdf/i18n-compliance`), client-side RTL direction detection,
 * SHA-256 bundle digest computation, and CloudEvents 1.0 SSE streaming.
 */

export type TextDirection = 'LTR' | 'RTL';

export type ComplianceRegime =
  | 'GDPR'
  | 'HIPAA'
  | 'DPDP_IN'
  | 'SOC2'
  | 'CCPA'
  | 'ISO27001';

export type PackStatus = 'ACTIVE' | 'DRAFT' | 'ARCHIVED' | 'DELETED';

export const R33_PRIMARY_ENDPOINT =
  '/api/v2/rj_stirling_pdf/full-i18n-rtl-regional-compliance-pack';
export const R33_ALIAS_ENDPOINT = '/api/v2/rj_stirling_pdf/i18n-compliance';
export const R33_CLOUDEVENT_TYPE =
  'com.signet.r43.full_i18n_rtl_regional_compliance_pack.v1';

export const RTL_LANGUAGE_PREFIXES = new Set<string>(['ar', 'he', 'fa', 'ur']);
export const SUPPORTED_COMPLIANCE_REGIMES: readonly ComplianceRegime[] = [
  'GDPR',
  'HIPAA',
  'DPDP_IN',
  'SOC2',
  'CCPA',
  'ISO27001',
] as const;

export const MIN_RETENTION_DAYS = 30;
export const MAX_RETENTION_DAYS = 3650;

export interface I18nCompliancePack {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  locale: string;
  direction: TextDirection;
  complianceRegime: ComplianceRegime;
  residencyRegion: string;
  retentionDays: number;
  bundleSha256: string;
  status: PackStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CloudEventEnvelope {
  specversion: string;
  id: string;
  source: string;
  type: string;
  subject: string;
  time: string;
  datacontenttype: string;
  data: Record<string, unknown>;
}

export interface CreatePackInput {
  idempotencyKey?: string;
  locale: string;
  complianceRegime: ComplianceRegime;
  residencyRegion: string;
  retentionDays: number;
  bundleContent?: string;
  bundleSha256?: string;
  status?: Exclude<PackStatus, 'DELETED'>;
}

export interface UpdatePackInput {
  expectedVersion: number;
  locale?: string;
  complianceRegime?: ComplianceRegime;
  residencyRegion?: string;
  retentionDays?: number;
  bundleContent?: string;
  bundleSha256?: string;
  status?: Exclude<PackStatus, 'DELETED'>;
}

export interface CreatePackResponse {
  pack: I18nCompliancePack;
  replayed: boolean;
  event: CloudEventEnvelope;
}

export interface ListPacksQuery {
  locale?: string;
  complianceRegime?: ComplianceRegime;
  status?: PackStatus;
  limit?: number;
  offset?: number;
}

export interface ListPacksResponse {
  tenantId: string;
  count: number;
  items: I18nCompliancePack[];
}

export interface GetPackResponse {
  pack: I18nCompliancePack;
}

export interface UpdatePackResponse {
  pack: I18nCompliancePack;
  event: CloudEventEnvelope;
}

export interface DeletePackResponse {
  id: string;
  status: 'DELETED';
  deleted: boolean;
  event: CloudEventEnvelope;
}

export interface UsageEntry {
  id: string;
  tenantId: string;
  packId: string | null;
  operation: string;
  actorId: string;
  locale: string | null;
  complianceRegime: string | null;
  units: number;
  eventId: string;
  createdAt: string;
}

export interface UsageSummary {
  tenantId: string;
  totalOperations: number;
  totalUnits: number;
  byOperation: Record<string, number>;
  byRegime: Record<string, number>;
  recentEntries: UsageEntry[];
}

export interface R33AdapterConfig {
  baseUrl?: string;
  endpointPath?: string;
  tenantId: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export class R33ComplianceApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly retryable: boolean;
  public readonly retryAfterSeconds?: number;
  public readonly correlationId?: string;

  constructor(params: {
    status: number;
    code: string;
    message: string;
    retryable?: boolean;
    retryAfterSeconds?: number;
    correlationId?: string;
  }) {
    super(params.message);
    this.name = 'R33ComplianceApiError';
    this.status = params.status;
    this.code = params.code;
    this.retryable = Boolean(params.retryable);
    this.retryAfterSeconds = params.retryAfterSeconds;
    this.correlationId = params.correlationId;
  }
}

export function detectTextDirection(locale: string): TextDirection {
  const trimmed = (locale ?? '').trim().replace('_', '-');
  const primary = trimmed.split('-')[0]?.toLowerCase() ?? '';
  return RTL_LANGUAGE_PREFIXES.has(primary) ? 'RTL' : 'LTR';
}

export function applyDocumentDirection(locale: string, doc?: Document): TextDirection {
  const direction = detectTextDirection(locale);
  const targetDoc = doc ?? (typeof document !== 'undefined' ? document : undefined);
  if (targetDoc?.documentElement) {
    targetDoc.documentElement.setAttribute('lang', locale.trim().replace('_', '-'));
    targetDoc.documentElement.setAttribute('dir', direction.toLowerCase());
  }
  return direction;
}

export function isValidComplianceRegime(regime: string): regime is ComplianceRegime {
  return (SUPPORTED_COMPLIANCE_REGIMES as readonly string[]).includes(
    (regime ?? '').trim().toUpperCase(),
  );
}

export function validateRetentionDays(days: number): boolean {
  return Number.isInteger(days) && days >= MIN_RETENTION_DAYS && days <= MAX_RETENTION_DAYS;
}

export async function computeBundleSha256(content: string): Promise<string> {
  const encoder = new TextEncoder();
  const data = encoder.encode(content);
  const hashBuffer = await crypto.subtle.digest('SHA-256', data);
  const bytes = new Uint8Array(hashBuffer);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

export class FullI18nRtlRegionalCompliancePackAdapter {
  private readonly baseEndpoint: string;
  private readonly tenantId: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: R33AdapterConfig) {
    const origin = (config.baseUrl ?? '').replace(/\/+$/, '');
    const path = (config.endpointPath ?? R33_PRIMARY_ENDPOINT).replace(/\/+$/, '');
    this.baseEndpoint = `${origin}${path}`;
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.apiKey = config.apiKey;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createPack(
    input: CreatePackInput,
    idempotencyKey?: string,
  ): Promise<CreatePackResponse> {
    const headers: Record<string, string> = {};
    const key = idempotencyKey ?? input.idempotencyKey;
    if (key) {
      headers['Idempotency-Key'] = key;
    }
    return this.requestJson<CreatePackResponse>('', {
      method: 'POST',
      headers,
      body: JSON.stringify(input),
    });
  }

  async listPacks(query: ListPacksQuery = {}): Promise<ListPacksResponse> {
    const params = new URLSearchParams();
    if (query.locale) params.set('locale', query.locale);
    if (query.complianceRegime) params.set('complianceRegime', query.complianceRegime);
    if (query.status) params.set('status', query.status);
    if (query.limit !== undefined) params.set('limit', String(query.limit));
    if (query.offset !== undefined) params.set('offset', String(query.offset));
    const qs = params.toString();
    return this.requestJson<ListPacksResponse>(qs ? `?${qs}` : '', { method: 'GET' });
  }

  async getPack(id: string): Promise<GetPackResponse> {
    return this.requestJson<GetPackResponse>(`/${encodeURIComponent(id)}`, {
      method: 'GET',
    });
  }

  async updatePack(id: string, input: UpdatePackInput): Promise<UpdatePackResponse> {
    return this.requestJson<UpdatePackResponse>(`/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: {
        'If-Match': `"${input.expectedVersion}"`,
      },
      body: JSON.stringify(input),
    });
  }

  async deletePack(id: string): Promise<DeletePackResponse> {
    return this.requestJson<DeletePackResponse>(`/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    });
  }

  async getUsage(limit = 100): Promise<UsageSummary> {
    return this.requestJson<UsageSummary>(`/usage?limit=${encodeURIComponent(String(limit))}`, {
      method: 'GET',
    });
  }

  async subscribeStream(
    onEvent: (event: CloudEventEnvelope) => void,
    signal?: AbortSignal,
  ): Promise<void> {
    const response = await this.fetchImpl(`${this.baseEndpoint}/stream`, {
      method: 'GET',
      headers: this.buildHeaders({ Accept: 'text/event-stream' }),
      signal,
    });
    if (!response.ok || !response.body) {
      throw await this.toApiError(response);
    }

    const reader = response.body.getReader();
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
          const parsed = JSON.parse(dataLines.join('\n')) as Partial<CloudEventEnvelope>;
          if (parsed.type === R33_CLOUDEVENT_TYPE && parsed.id) {
            onEvent(parsed as CloudEventEnvelope);
          }
        } catch {
          // Ignore non-JSON keepalive frames.
        }
      }
    }
  }

  private buildHeaders(extra: Record<string, string> = {}): Record<string, string> {
    const headers: Record<string, string> = {
      'X-Tenant-Id': this.tenantId,
      ...extra,
    };
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    return headers;
  }

  private async requestJson<T>(suffix: string, init: RequestInit): Promise<T> {
    const extraHeaders: Record<string, string> = {
      Accept: 'application/json',
      ...(init.body ? { 'Content-Type': 'application/json' } : {}),
      ...((init.headers as Record<string, string> | undefined) ?? {}),
    };
    const response = await this.fetchImpl(`${this.baseEndpoint}${suffix}`, {
      ...init,
      headers: this.buildHeaders(extraHeaders),
    });
    if (!response.ok) {
      throw await this.toApiError(response);
    }
    return (await response.json()) as T;
  }

  private async toApiError(response: Response): Promise<R33ComplianceApiError> {
    let payload: Record<string, unknown> = {};
    try {
      payload = (await response.json()) as Record<string, unknown>;
    } catch {
      // Fallback to status text if response body is not JSON.
    }
    const retryAfterHeader = response.headers.get('Retry-After');
    const retryAfterSeconds =
      typeof payload.retryAfterSeconds === 'number'
        ? payload.retryAfterSeconds
        : retryAfterHeader
          ? Number.parseInt(retryAfterHeader, 10)
          : undefined;
    return new R33ComplianceApiError({
      status: response.status,
      code: typeof payload.code === 'string' ? payload.code : `HTTP_${response.status}`,
      message:
        typeof payload.message === 'string'
          ? payload.message
          : response.statusText || 'Request failed',
      retryable: Boolean(payload.retryable),
      retryAfterSeconds: Number.isFinite(retryAfterSeconds) ? retryAfterSeconds : undefined,
      correlationId:
        typeof payload.correlationId === 'string' ? payload.correlationId : undefined,
    });
  }
}
