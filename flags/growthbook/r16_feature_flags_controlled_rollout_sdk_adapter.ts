/**
 * R43-F25: R16 Feature Flags & Controlled Rollout SDK — Typed Client & Evaluation Contract.
 * Connects to `/api/v2/rj_stirling_pdf/r16-feature-flags-controlled-rollout-sdk`
 * (and alias `/api/v2/rj_stirling_pdf/feature-flags`).
 */

export const R25_FLAGS_PRIMARY_BASE_PATH =
  '/api/v2/rj_stirling_pdf/r16-feature-flags-controlled-rollout-sdk';

export const R25_FLAGS_ALIAS_BASE_PATH = '/api/v2/rj_stirling_pdf/feature-flags';

export const R25_CLOUD_EVENT_TYPE =
  'com.signet.r43.r16_feature_flags_controlled_rollout_sdk.v1';

export type FlagEvaluationReason =
  | 'KILL_SWITCH'
  | 'TARGETING_OVERRIDE'
  | 'ROLLOUT_MATCH'
  | 'ROLLOUT_MISS';

export interface CreateFlagRequest {
  flagKey: string;
  description?: string;
  enabled?: boolean;
  rolloutPercentage: number;
  targetingRules?: Record<string, string>;
  variants?: string[];
  salt?: string;
}

export interface UpdateFlagRequest {
  description?: string;
  enabled?: boolean;
  rolloutPercentage?: number;
  targetingRules?: Record<string, string>;
  variants?: string[];
  salt?: string;
  expectedVersion: number;
}

export interface EvaluateFlagRequest {
  subjectId: string;
  targetingAttributes?: Record<string, string>;
}

export interface FeatureFlagRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  flagKey: string;
  description: string;
  enabled: boolean;
  rolloutPercentage: number;
  targetingRules: Record<string, string>;
  variants: string[];
  salt: string;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface FlagEvaluationResult {
  evaluationId: string;
  flagId: string;
  tenantId: string;
  flagKey: string;
  subjectId: string;
  bucket: number;
  matched: boolean;
  variant: string;
  reason: FlagEvaluationReason;
  targetingAttributes: Record<string, string>;
  evaluatedBy: string;
  evaluatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  flagId: string | null;
  flagKey: string | null;
  action: string;
  actorId: string;
  units: number;
  metadata: Record<string, unknown>;
  recordedAt: string;
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  specversion: '1.0';
  id: string;
  source: string;
  type: typeof R25_CLOUD_EVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: 'application/json';
  data: T;
}

export interface R25FlagsClientOptions {
  baseUrl?: string;
  basePath?: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export class R25FlagsApiError extends Error {
  readonly status: number;
  readonly errorCode: string;
  readonly details?: unknown;

  constructor(status: number, errorCode: string, message: string, details?: unknown) {
    super(message);
    this.name = 'R25FlagsApiError';
    this.status = status;
    this.errorCode = errorCode;
    this.details = details;
  }
}

export class R25FeatureFlagsAdapter {
  private readonly baseUrl: string;
  private readonly basePath: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R25FlagsClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    this.basePath = (options.basePath ?? R25_FLAGS_PRIMARY_BASE_PATH).replace(/\/+$/, '');
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch.bind(globalThis);
  }

  async createFlag(
    request: CreateFlagRequest,
    idempotencyKey?: string,
  ): Promise<FeatureFlagRecord> {
    const headers: Record<string, string> = {};
    if (idempotencyKey) {
      headers['Idempotency-Key'] = idempotencyKey;
    }
    return this.request<FeatureFlagRecord>('', {
      method: 'POST',
      headers,
      body: JSON.stringify(request),
    });
  }

  async listFlags(): Promise<FeatureFlagRecord[]> {
    return this.request<FeatureFlagRecord[]>('', { method: 'GET' });
  }

  async getFlag(id: string): Promise<FeatureFlagRecord> {
    return this.request<FeatureFlagRecord>(`/${encodeURIComponent(id)}`, { method: 'GET' });
  }

  async updateFlag(id: string, request: UpdateFlagRequest): Promise<FeatureFlagRecord> {
    return this.request<FeatureFlagRecord>(`/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body: JSON.stringify(request),
    });
  }

  async evaluateFlag(id: string, request: EvaluateFlagRequest): Promise<FlagEvaluationResult> {
    return this.request<FlagEvaluationResult>(`/${encodeURIComponent(id)}/evaluate`, {
      method: 'POST',
      body: JSON.stringify(request),
    });
  }

  async deleteFlag(id: string): Promise<{ deleted: boolean; id: string }> {
    return this.request<{ deleted: boolean; id: string }>(`/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    });
  }

  async listUsage(): Promise<UsageLedgerRecord[]> {
    return this.request<UsageLedgerRecord[]>('/usage', { method: 'GET' });
  }

  getStreamUrl(): string {
    return `${this.baseUrl}${this.basePath}/stream`;
  }

  /**
   * Computes the exact same SHA-256 deterministic sticky bucket [0.00, 99.99] as the JVM backend
   * using Web Crypto (`crypto.subtle.digest('SHA-256', ...)`).
   */
  static async computeStickyBucket(
    salt: string,
    flagKey: string,
    subjectId: string,
  ): Promise<number> {
    const payload = new TextEncoder().encode(`${salt}:${flagKey}:${subjectId}`);
    const digestBuffer = await globalThis.crypto.subtle.digest('SHA-256', payload);
    const view = new DataView(digestBuffer);
    const signedInt32 = view.getInt32(0, false);
    const floorMod = ((signedInt32 % 10000) + 10000) % 10000;
    return floorMod / 100.0;
  }

  private async request<T>(path: string, init: RequestInit): Promise<T> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      ...(init.headers as Record<string, string> | undefined),
    };
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }

    const response = await this.fetchImpl(`${this.baseUrl}${this.basePath}${path}`, {
      ...init,
      headers,
    });

    const text = await response.text();
    const parsed = text ? JSON.parse(text) : undefined;

    if (!response.ok) {
      throw new R25FlagsApiError(
        response.status,
        parsed?.error ?? 'REQUEST_FAILED',
        parsed?.message ?? `Request failed with HTTP ${response.status}`,
        parsed,
      );
    }

    return parsed as T;
  }
}
