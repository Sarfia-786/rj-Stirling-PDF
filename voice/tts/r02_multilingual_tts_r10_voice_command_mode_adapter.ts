/**
 * Typed TypeScript client & contract adapter for R43-F29
 * (R02 Multilingual TTS & R10 Voice Command Mode).
 */

export const R29_VOICE_PRIMARY_BASE_PATH =
  '/api/v2/rj_stirling_pdf/r02-multilingual-tts-r10-voice-command-mode' as const;

export const R29_VOICE_ALIAS_BASE_PATH =
  '/api/v2/rj_stirling_pdf/voice-tts' as const;

export const R29_CLOUD_EVENT_TYPE =
  'com.signet.r43.r02_multilingual_tts_r10_voice_command_mode.v1' as const;

export const SUPPORTED_VOICE_LOCALES = [
  'en-US',
  'en-GB',
  'es-ES',
  'fr-FR',
  'de-DE',
  'hi-IN',
  'pa-IN',
  'ja-JP',
  'ar-SA',
] as const;

export type SupportedVoiceLocale = (typeof SUPPORTED_VOICE_LOCALES)[number];

export type VoiceJobStatus =
  | 'READY'
  | 'SYNTHESIZING'
  | 'COMPLETED'
  | 'ARCHIVED'
  | 'FAILED';

export type VoiceCommandIntent =
  | 'MERGE_PDF'
  | 'SPLIT_PDF'
  | 'ROTATE_PAGE'
  | 'REDACT_PII'
  | 'EXPORT_PDFA'
  | 'UNKNOWN';

export interface CreateVoiceJobRequest {
  textContent: string;
  locale: SupportedVoiceLocale;
  voiceId?: string;
  speedRate?: number;
  ssmlMode?: boolean;
  commandIntent?: string;
}

export interface UpdateVoiceJobRequest {
  textContent?: string;
  locale?: SupportedVoiceLocale;
  voiceId?: string;
  speedRate?: number;
  ssmlMode?: boolean;
  commandIntent?: string;
  status?: VoiceJobStatus;
  expectedVersion: number;
}

export interface VoiceCommandRequest {
  utterance: string;
  locale?: SupportedVoiceLocale;
}

export interface VoiceJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  textContent: string;
  locale: SupportedVoiceLocale;
  voiceId: string;
  speedRate: number;
  ssmlMode: boolean;
  commandIntent: string;
  audioSha256: string;
  durationMs: number;
  status: VoiceJobStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface VoiceCommandResult {
  utterance: string;
  intent: VoiceCommandIntent;
  confidence: number;
  locale: SupportedVoiceLocale;
  parameters: Record<string, string>;
  matchedTokens: string[];
  evaluatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  jobId: string;
  principalId: string;
  operation: string;
  locale: SupportedVoiceLocale;
  characterCount: number;
  durationMs: number;
  audioSha256: string;
  recordedAt: string;
}

export interface CloudEventEnvelope<TData = Record<string, unknown>> {
  specversion: '1.0';
  id: string;
  source: string;
  type: typeof R29_CLOUD_EVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: 'application/json';
  tenantid: string;
  correlationid: string;
  data: TData;
}

export interface CreateVoiceJobResponse {
  job: VoiceJobRecord;
  replayed: boolean;
  event: CloudEventEnvelope;
  correlationId: string;
}

export interface VoiceJobListResponse {
  tenantId: string;
  count: number;
  items: VoiceJobRecord[];
  correlationId: string;
}

export interface VoiceJobSingleResponse {
  job: VoiceJobRecord;
  correlationId: string;
}

export interface VoiceCommandResponse {
  result: VoiceCommandResult;
  correlationId: string;
}

export interface VoiceUsageResponse {
  tenantId: string;
  count: number;
  items: UsageLedgerRecord[];
  correlationId: string;
}

export interface DeleteVoiceJobResponse {
  deleted: boolean;
  id: string;
  correlationId: string;
}

export interface VoiceApiErrorBody {
  code: string;
  message: string;
  retryable: boolean;
  correlationId: string;
  timestamp: string;
}

export class R29VoiceApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly retryable: boolean;
  public readonly correlationId: string;

  constructor(status: number, body: VoiceApiErrorBody) {
    super(body.message || `Voice TTS API error (${status})`);
    this.name = 'R29VoiceApiError';
    this.status = status;
    this.code = body.code || 'UNKNOWN_ERROR';
    this.retryable = Boolean(body.retryable);
    this.correlationId = body.correlationId || '';
  }
}

export interface R29VoiceClientOptions {
  baseUrl?: string;
  basePath?: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export class R29VoiceTtsAdapter {
  private readonly endpointBase: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R29VoiceClientOptions = {}) {
    const baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    const basePath = options.basePath ?? R29_VOICE_PRIMARY_BASE_PATH;
    this.endpointBase = `${baseUrl}${basePath}`;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  public async createJob(
    request: CreateVoiceJobRequest,
    idempotencyKey?: string,
    correlationId?: string,
  ): Promise<CreateVoiceJobResponse> {
    const extraHeaders: Record<string, string> = {};
    if (idempotencyKey) {
      extraHeaders['Idempotency-Key'] = idempotencyKey;
    }
    return this.requestJson<CreateVoiceJobResponse>(
      'POST',
      '',
      request,
      extraHeaders,
      correlationId,
    );
  }

  public async listJobs(correlationId?: string): Promise<VoiceJobListResponse> {
    return this.requestJson<VoiceJobListResponse>('GET', '', undefined, {}, correlationId);
  }

  public async getJob(id: string, correlationId?: string): Promise<VoiceJobSingleResponse> {
    return this.requestJson<VoiceJobSingleResponse>(
      'GET',
      `/${encodeURIComponent(id)}`,
      undefined,
      {},
      correlationId,
    );
  }

  public async updateJob(
    id: string,
    request: UpdateVoiceJobRequest,
    correlationId?: string,
  ): Promise<VoiceJobSingleResponse> {
    return this.requestJson<VoiceJobSingleResponse>(
      'PATCH',
      `/${encodeURIComponent(id)}`,
      request,
      {},
      correlationId,
    );
  }

  public async parseVoiceCommand(
    request: VoiceCommandRequest,
    correlationId?: string,
  ): Promise<VoiceCommandResponse> {
    return this.requestJson<VoiceCommandResponse>(
      'POST',
      '/command',
      request,
      {},
      correlationId,
    );
  }

  public async deleteJob(id: string, correlationId?: string): Promise<DeleteVoiceJobResponse> {
    return this.requestJson<DeleteVoiceJobResponse>(
      'DELETE',
      `/${encodeURIComponent(id)}`,
      undefined,
      {},
      correlationId,
    );
  }

  public async listUsage(correlationId?: string): Promise<VoiceUsageResponse> {
    return this.requestJson<VoiceUsageResponse>('GET', '/usage', undefined, {}, correlationId);
  }

  public getStreamUrl(): string {
    return `${this.endpointBase}/stream`;
  }

  private async requestJson<TResponse>(
    method: string,
    pathSuffix: string,
    body?: unknown,
    extraHeaders: Record<string, string> = {},
    correlationId?: string,
  ): Promise<TResponse> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      ...extraHeaders,
    };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    if (this.bearerToken) {
      headers['Authorization'] = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    if (correlationId) {
      headers['X-Correlation-Id'] = correlationId;
    }

    const response = await this.fetchImpl(`${this.endpointBase}${pathSuffix}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
      cache: 'no-store',
    });

    const parsed = (await response.json()) as unknown;
    if (!response.ok) {
      throw new R29VoiceApiError(response.status, parsed as VoiceApiErrorBody);
    }
    return parsed as TResponse;
  }
}
