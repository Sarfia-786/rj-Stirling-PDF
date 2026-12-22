/**
 * TypeScript client adapter for R43-F64 (High-Throughput Async gRPC/S3 API).
 * Communicates with /api/v2/rj_stirling_pdf/high-throughput-async-grpc-s3-api
 * (alias: /api/v2/rj_stirling_pdf/async-grpc).
 */

export type AsyncGrpcPriorityClass = 'BULK' | 'STANDARD' | 'REALTIME_HIGH';

export type AsyncGrpcJobStatus = 'QUEUED' | 'DISPATCHED' | 'COMPLETED' | 'FAILED';

export interface CreateAsyncGrpcJobRequest {
  pipelineName: string;
  inputS3Uri: string;
  outputS3Uri: string;
  workerConcurrency: number;
  priorityClass: AsyncGrpcPriorityClass;
  idempotencyKey?: string;
}

export interface UpdateAsyncGrpcJobRequest {
  pipelineName?: string;
  inputS3Uri?: string;
  outputS3Uri?: string;
  workerConcurrency?: number;
  priorityClass?: AsyncGrpcPriorityClass;
  status?: AsyncGrpcJobStatus;
  version: number;
}

export interface AsyncGrpcJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  pipelineName: string;
  inputS3Uri: string;
  outputS3Uri: string;
  workerConcurrency: number;
  priorityClass: AsyncGrpcPriorityClass;
  jobHmac: string;
  status: AsyncGrpcJobStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  jobId: string;
  operation: string;
  actorId: string;
  idempotencyKey?: string | null;
  workerConcurrency: number;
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

export interface AsyncGrpcClientOptions {
  baseUrl: string;
  tenantId: string;
  bearerToken: string;
  useShortAlias?: boolean;
  fetchImpl?: typeof fetch;
}

export class AsyncGrpcApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly retryable: boolean;
  readonly correlationId: string;

  constructor(
    status: number,
    code: string,
    message: string,
    retryable: boolean,
    correlationId: string,
  ) {
    super(message);
    this.name = 'AsyncGrpcApiError';
    this.status = status;
    this.code = code;
    this.retryable = retryable;
    this.correlationId = correlationId;
  }
}

export class HighThroughputAsyncGrpcS3ApiAdapter {
  private readonly endpointBase: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: AsyncGrpcClientOptions) {
    const trimmedBase = options.baseUrl.replace(/\/+$/, '');
    const path = options.useShortAlias
      ? '/api/v2/rj_stirling_pdf/async-grpc'
      : '/api/v2/rj_stirling_pdf/high-throughput-async-grpc-s3-api';
    this.endpointBase = `${trimmedBase}${path}`;
    this.tenantId = options.tenantId;
    this.bearerToken = options.bearerToken;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  async createJob(
    payload: CreateAsyncGrpcJobRequest,
    idempotencyKey: string,
    correlationId?: string,
  ): Promise<{ job: AsyncGrpcJobRecord; replayed: boolean; status: number }> {
    const res = await this.fetchImpl(this.endpointBase, {
      method: 'POST',
      headers: this.buildHeaders(true, correlationId, idempotencyKey),
      body: JSON.stringify(payload),
    });
    const job = await this.parseJsonOrThrow<AsyncGrpcJobRecord>(res);
    return {
      job,
      replayed: res.headers.get('X-Idempotency-Replayed') === 'true',
      status: res.status,
    };
  }

  async listJobs(
    limit = 50,
    offset = 0,
    correlationId?: string,
  ): Promise<ListResponse<AsyncGrpcJobRecord>> {
    const url = `${this.endpointBase}?limit=${encodeURIComponent(String(limit))}&offset=${encodeURIComponent(String(offset))}`;
    const res = await this.fetchImpl(url, {
      method: 'GET',
      headers: this.buildHeaders(false, correlationId),
    });
    return this.parseJsonOrThrow<ListResponse<AsyncGrpcJobRecord>>(res);
  }

  async getJob(id: string, correlationId?: string): Promise<AsyncGrpcJobRecord> {
    const res = await this.fetchImpl(`${this.endpointBase}/${encodeURIComponent(id)}`, {
      method: 'GET',
      headers: this.buildHeaders(false, correlationId),
    });
    return this.parseJsonOrThrow<AsyncGrpcJobRecord>(res);
  }

  async updateJob(
    id: string,
    payload: UpdateAsyncGrpcJobRequest,
    correlationId?: string,
  ): Promise<AsyncGrpcJobRecord> {
    const res = await this.fetchImpl(`${this.endpointBase}/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      headers: this.buildHeaders(true, correlationId),
      body: JSON.stringify(payload),
    });
    return this.parseJsonOrThrow<AsyncGrpcJobRecord>(res);
  }

  async deleteJob(id: string, correlationId?: string): Promise<void> {
    const res = await this.fetchImpl(`${this.endpointBase}/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      headers: this.buildHeaders(false, correlationId),
    });
    if (!res.ok) {
      await this.throwApiError(res);
    }
  }

  async listUsage(
    jobId?: string,
    limit = 50,
    correlationId?: string,
  ): Promise<ListResponse<UsageLedgerRecord>> {
    const params = new URLSearchParams({ limit: String(limit) });
    if (jobId) {
      params.set('jobId', jobId);
    }
    const res = await this.fetchImpl(`${this.endpointBase}/usage?${params.toString()}`, {
      method: 'GET',
      headers: this.buildHeaders(false, correlationId),
    });
    return this.parseJsonOrThrow<ListResponse<UsageLedgerRecord>>(res);
  }

  eventsUrl(): string {
    return `${this.endpointBase}/events`;
  }

  private buildHeaders(
    hasBody: boolean,
    correlationId?: string,
    idempotencyKey?: string,
  ): Record<string, string> {
    const headers: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      'X-Tenant-Id': this.tenantId,
      Accept: 'application/json',
    };
    if (hasBody) {
      headers['Content-Type'] = 'application/json';
    }
    if (correlationId) {
      headers['X-Correlation-Id'] = correlationId;
    }
    if (idempotencyKey) {
      headers['Idempotency-Key'] = idempotencyKey;
    }
    return headers;
  }

  private async parseJsonOrThrow<T>(res: Response): Promise<T> {
    if (!res.ok) {
      await this.throwApiError(res);
    }
    return (await res.json()) as T;
  }

  private async throwApiError(res: Response): Promise<never> {
    let code = 'UNKNOWN_ERROR';
    let message = `Request failed with HTTP ${res.status}`;
    let retryable = res.status >= 500 || res.status === 429;
    let correlationId = res.headers.get('X-Correlation-Id') ?? '';
    try {
      const body = (await res.json()) as Record<string, unknown>;
      if (typeof body.code === 'string') code = body.code;
      if (typeof body.message === 'string') message = body.message;
      if (typeof body.retryable === 'boolean') retryable = body.retryable;
      if (typeof body.correlationId === 'string') correlationId = body.correlationId;
    } catch {
      // Keep defaults when error body is not JSON.
    }
    throw new AsyncGrpcApiError(res.status, code, message, retryable, correlationId);
  }
}
