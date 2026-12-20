/**
 * Typed client and progressive disclosure contract for R43-F19:
 * Zero-Friction Importer & Interactive Templates.
 */

export type OnboardingStage =
  | 'DISCOVERY'
  | 'TEMPLATE_SELECTED'
  | 'IMPORT_VALIDATED'
  | 'COMPLETED';

export const ONBOARDING_STAGE_ORDER: readonly OnboardingStage[] = [
  'DISCOVERY',
  'TEMPLATE_SELECTED',
  'IMPORT_VALIDATED',
  'COMPLETED',
] as const;

export const ALLOWED_STAGE_TRANSITIONS: Readonly<Record<OnboardingStage, OnboardingStage | null>> = {
  DISCOVERY: 'TEMPLATE_SELECTED',
  TEMPLATE_SELECTED: 'IMPORT_VALIDATED',
  IMPORT_VALIDATED: 'COMPLETED',
  COMPLETED: null,
};

export interface ProgressiveDisclosureContract {
  readonly stage: OnboardingStage;
  readonly visiblePanels: readonly string[];
  readonly nextStage: OnboardingStage | null;
  readonly completionPercent: number;
}

export const PROGRESSIVE_DISCLOSURE_STAGES: Readonly<
  Record<OnboardingStage, ProgressiveDisclosureContract>
> = {
  DISCOVERY: {
    stage: 'DISCOVERY',
    visiblePanels: ['source_format_picker', 'sample_dropzone'],
    nextStage: 'TEMPLATE_SELECTED',
    completionPercent: 25,
  },
  TEMPLATE_SELECTED: {
    stage: 'TEMPLATE_SELECTED',
    visiblePanels: ['source_format_picker', 'template_dag_preview', 'step_config_drawer'],
    nextStage: 'IMPORT_VALIDATED',
    completionPercent: 50,
  },
  IMPORT_VALIDATED: {
    stage: 'IMPORT_VALIDATED',
    visiblePanels: ['template_dag_preview', 'validation_summary', 'launch_confirmation'],
    nextStage: 'COMPLETED',
    completionPercent: 75,
  },
  COMPLETED: {
    stage: 'COMPLETED',
    visiblePanels: ['completion_banner', 'imported_workspace_links'],
    nextStage: null,
    completionPercent: 100,
  },
};

export function canTransitionStage(from: OnboardingStage, to: OnboardingStage): boolean {
  return ALLOWED_STAGE_TRANSITIONS[from] === to;
}

export function getNextStage(current: OnboardingStage): OnboardingStage | null {
  return ALLOWED_STAGE_TRANSITIONS[current];
}

export interface TemplateStepNode {
  stepId: string;
  title: string;
  dependsOn: string[];
  config?: Record<string, unknown>;
}

export interface CreateOnboardingRequest {
  templateKey: string;
  sourceFormat: string;
  importedItemCount?: number;
  steps: TemplateStepNode[];
  metadata?: Record<string, unknown>;
}

export interface AdvanceStageRequest {
  targetStage: OnboardingStage;
  expectedVersion: number;
  importedItemCount?: number;
  note?: string;
}

export interface OnboardingProgressRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  templateKey: string;
  sourceFormat: string;
  currentStage: OnboardingStage;
  stepOrder: string[];
  templateSha256: string;
  importedItemCount: number;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface OnboardingEventRecord {
  eventId: string;
  onboardingId: string;
  tenantId: string;
  eventType: string;
  fromStage: OnboardingStage | null;
  toStage: OnboardingStage;
  cloudEventJson: string;
  actorId: string;
  occurredAt: string;
}

export interface UsageLedgerRecord {
  ledgerId: string;
  tenantId: string;
  onboardingId: string | null;
  operation: string;
  actorId: string;
  importedItemCount: number;
  latencyMs: number;
  httpStatus: number;
  correlationId: string;
  recordedAt: string;
}

export interface CreateOnboardingResponse {
  record: OnboardingProgressRecord;
  replayed: boolean;
  latencyMs: number;
  event?: OnboardingEventRecord;
  correlationId: string;
}

export interface ListOnboardingResponse {
  tenantId: string;
  items: OnboardingProgressRecord[];
  count: number;
  correlationId: string;
}

export interface GetOnboardingResponse {
  record: OnboardingProgressRecord;
  events: OnboardingEventRecord[];
  correlationId: string;
}

export interface AdvanceStageResponse {
  record: OnboardingProgressRecord;
  event: OnboardingEventRecord;
  latencyMs: number;
  correlationId: string;
}

export interface DeleteOnboardingResponse {
  deleted: boolean;
  id: string;
  tenantId: string;
  correlationId: string;
}

export interface UsageLedgerResponse {
  tenantId: string;
  entries: UsageLedgerRecord[];
  count: number;
  correlationId: string;
}

export interface OnboardingApiError {
  code: string;
  message: string;
  retryable: boolean;
  retryAfterSeconds?: number;
  correlationId: string;
  timestamp: string;
}

export class OnboardingClientError extends Error {
  readonly status: number;
  readonly payload: OnboardingApiError;

  constructor(status: number, payload: OnboardingApiError) {
    super(`${payload.code}: ${payload.message}`);
    this.name = 'OnboardingClientError';
    this.status = status;
    this.payload = payload;
  }
}

export interface ZeroFrictionImporterClientOptions {
  baseUrl?: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export const DEFAULT_R19_BASE_PATH =
  '/api/v2/rj_stirling_pdf/zero-friction-importer-interactive-templates';

export class ZeroFrictionImporterClient {
  private readonly baseUrl: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: ZeroFrictionImporterClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? DEFAULT_R19_BASE_PATH).replace(/\/+$/, '');
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  async createOnboarding(
    request: CreateOnboardingRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<CreateOnboardingResponse> {
    return this.requestJson<CreateOnboardingResponse>('', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Idempotency-Key': idempotencyKey,
        ...(correlationId ? { 'X-Correlation-Id': correlationId } : {}),
      },
      body: JSON.stringify(request),
    });
  }

  async listOnboarding(correlationId?: string): Promise<ListOnboardingResponse> {
    return this.requestJson<ListOnboardingResponse>('', {
      method: 'GET',
      headers: correlationId ? { 'X-Correlation-Id': correlationId } : undefined,
    });
  }

  async getOnboarding(id: string, correlationId?: string): Promise<GetOnboardingResponse> {
    return this.requestJson<GetOnboardingResponse>(`/${encodeURIComponent(id)}`, {
      method: 'GET',
      headers: correlationId ? { 'X-Correlation-Id': correlationId } : undefined,
    });
  }

  async advanceStage(
    id: string,
    request: AdvanceStageRequest,
    correlationId?: string,
  ): Promise<AdvanceStageResponse> {
    return this.requestJson<AdvanceStageResponse>(`/${encodeURIComponent(id)}/stage`, {
      method: 'PATCH',
      headers: {
        'Content-Type': 'application/json',
        ...(correlationId ? { 'X-Correlation-Id': correlationId } : {}),
      },
      body: JSON.stringify(request),
    });
  }

  async deleteOnboarding(id: string, correlationId?: string): Promise<DeleteOnboardingResponse> {
    return this.requestJson<DeleteOnboardingResponse>(`/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: correlationId ? { 'X-Correlation-Id': correlationId } : undefined,
    });
  }

  async getUsage(correlationId?: string): Promise<UsageLedgerResponse> {
    return this.requestJson<UsageLedgerResponse>('/usage', {
      method: 'GET',
      headers: correlationId ? { 'X-Correlation-Id': correlationId } : undefined,
    });
  }

  getStreamUrl(): string {
    return `${this.baseUrl}/stream`;
  }

  private async requestJson<T>(path: string, init: RequestInit): Promise<T> {
    const headers = new Headers(init.headers);
    headers.set('Accept', 'application/json');
    if (this.bearerToken) {
      headers.set('Authorization', `Bearer ${this.bearerToken}`);
    } else if (this.apiKey) {
      headers.set('X-API-Key', this.apiKey);
    }

    const response = await this.fetchImpl(`${this.baseUrl}${path}`, {
      ...init,
      headers,
      cache: 'no-store',
    });

    const body = (await response.json()) as T | OnboardingApiError;
    if (!response.ok) {
      throw new OnboardingClientError(response.status, body as OnboardingApiError);
    }
    return body as T;
  }
}
