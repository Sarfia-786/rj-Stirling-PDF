/**
 * TypeScript adapter for R43-F79 Open-Weight AI Model Research API.
 */

export type AiModelTaskDomain =
  | 'OCR'
  | 'LAYOUT_PARSE'
  | 'REDACTION_NER'
  | 'SUMMARIZATION';

export type AiModelLicenseTier =
  | 'APACHE_2'
  | 'MIT'
  | 'COMMERCIAL_OPEN'
  | 'RESEARCH_ONLY';

export type AiModelResearchStatus =
  | 'BENCHMARKING'
  | 'APPROVED'
  | 'REJECTED'
  | 'ARCHIVED';

export interface AiModelResearchRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  modelName: string;
  taskDomain: AiModelTaskDomain;
  licenseTier: AiModelLicenseTier;
  parameterCountM: number;
  localQuantized: boolean;
  evalHmac: string;
  status: AiModelResearchStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface AiModelUsageEvent {
  id: string;
  tenantId: string;
  modelId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string;
  parameterCountM: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface CreateAiModelResearchInput {
  idempotencyKey: string;
  modelName: string;
  taskDomain: AiModelTaskDomain;
  licenseTier: AiModelLicenseTier;
  parameterCountM: number;
  localQuantized?: boolean;
  status?: AiModelResearchStatus;
}

export interface UpdateAiModelResearchInput {
  modelName?: string;
  taskDomain?: AiModelTaskDomain;
  licenseTier?: AiModelLicenseTier;
  parameterCountM?: number;
  localQuantized?: boolean;
  status?: AiModelResearchStatus;
  expectedVersion?: number;
}

export interface StatusTransitionInput {
  status: AiModelResearchStatus;
  expectedVersion?: number;
}

export interface AdapterAuthConfig {
  baseUrl: string;
  tenantId: string;
  bearerToken?: string;
  apiKey?: string;
  correlationId?: string;
  fetchImpl?: typeof fetch;
}

export const R79_PRIMARY_ROUTE =
  '/api/v2/rj_stirling_pdf/open-weight-ai-model-research';
export const R79_ALIAS_ROUTE = '/api/v2/rj_stirling_pdf/ai-model-research';

export class OpenWeightAiModelResearchAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly correlationId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: AdapterAuthConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, '');
    this.tenantId = config.tenantId;
    this.bearerToken = config.bearerToken;
    this.apiKey = config.apiKey;
    this.correlationId = config.correlationId;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async create(
    input: CreateAiModelResearchInput
  ): Promise<{ data: AiModelResearchRecord; idempotentReplay: boolean }> {
    return this.request(R79_PRIMARY_ROUTE, {
      method: 'POST',
      headers: { 'Idempotency-Key': input.idempotencyKey },
      body: JSON.stringify(input),
    });
  }

  async list(params?: {
    status?: AiModelResearchStatus;
    taskDomain?: AiModelTaskDomain;
    limit?: number;
    offset?: number;
  }): Promise<{ items: AiModelResearchRecord[]; count: number }> {
    const query = new URLSearchParams();
    if (params?.status) query.set('status', params.status);
    if (params?.taskDomain) query.set('taskDomain', params.taskDomain);
    if (params?.limit !== undefined) query.set('limit', String(params.limit));
    if (params?.offset !== undefined) query.set('offset', String(params.offset));
    const suffix = query.toString() ? `?${query.toString()}` : '';
    return this.request(`${R79_PRIMARY_ROUTE}${suffix}`, { method: 'GET' });
  }

  async getById(id: string): Promise<{ data: AiModelResearchRecord }> {
    return this.request(`${R79_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'GET',
    });
  }

  async update(
    id: string,
    input: UpdateAiModelResearchInput
  ): Promise<{ data: AiModelResearchRecord }> {
    return this.request(`${R79_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body: JSON.stringify(input),
    });
  }

  async transitionStatus(
    id: string,
    input: StatusTransitionInput
  ): Promise<{ data: AiModelResearchRecord }> {
    return this.request(
      `${R79_PRIMARY_ROUTE}/${encodeURIComponent(id)}/status`,
      {
        method: 'POST',
        body: JSON.stringify(input),
      }
    );
  }

  async listUsage(
    id: string,
    limit?: number
  ): Promise<{ items: AiModelUsageEvent[]; count: number }> {
    const suffix = limit !== undefined ? `?limit=${limit}` : '';
    return this.request(
      `${R79_PRIMARY_ROUTE}/${encodeURIComponent(id)}/usage${suffix}`,
      { method: 'GET' }
    );
  }

  async remove(id: string): Promise<{ deleted: boolean; id: string }> {
    return this.request(`${R79_PRIMARY_ROUTE}/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    });
  }

  private async request<T>(path: string, init: RequestInit): Promise<T> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      'X-Tenant-Id': this.tenantId,
      ...(init.headers as Record<string, string> | undefined),
    };
    if (init.body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    }
    if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    if (this.correlationId) {
      headers['X-Correlation-Id'] = this.correlationId;
    }

    const response = await this.fetchImpl(`${this.baseUrl}${path}`, {
      ...init,
      headers,
    });
    const payload = await response.json();
    if (!response.ok) {
      const code = payload?.code ?? `HTTP_${response.status}`;
      const message = payload?.message ?? response.statusText;
      throw new Error(`[${code}] ${message}`);
    }
    return payload as T;
  }
}
