/**
 * R43-F13: R03 CloudEvents & Durable Workflow Bridge (Part of #5)
 * Typed TypeScript client & CloudEvents 1.0 contract adapter for n8n and external workflow engines.
 */

export const R03_CLOUDEVENTS_PRIMARY_BASE_PATH =
  '/api/v2/rj_stirling_pdf/r03-cloudevents-durable-workflow-bridge';
export const R03_CLOUDEVENTS_ALIAS_BASE_PATH =
  '/api/v2/rj_stirling_pdf/cloudevents-outbox';

export const R03_CLOUDEVENTS_SPEC_VERSION = '1.0' as const;
export const R03_DEFAULT_EVENT_TYPE =
  'com.signet.r43.r03_cloudevents_durable_workflow_bridge.v1' as const;
export const R03_SIGNATURE_HEADER = 'X-CloudEvents-Signature' as const;

export type OutboxStatus = 'PENDING' | 'RETRYING' | 'DELIVERED' | 'DEAD_LETTERED';

export type R03ErrorCode =
  | 'UNAUTHENTICATED'
  | 'TENANT_MISMATCH'
  | 'TENANT_HEADER_MISMATCH'
  | 'FORBIDDEN_ROLE'
  | 'INVALID_ZED_TOKEN'
  | 'INVALID_REQUEST'
  | 'NOT_FOUND'
  | 'IDEMPOTENCY_CONFLICT'
  | 'VERSION_CONFLICT'
  | 'RATE_LIMIT_EXCEEDED';

export interface CloudEventEnvelope<TData = Record<string, unknown>> {
  specversion: '1.0';
  type: string;
  id: string;
  source: string;
  subject: string;
  time: string;
  datacontenttype: 'application/json';
  tenantid: string;
  idempotencykey: string;
  targeturl: string;
  payloadsha256: string;
  hmacsignature: string;
  status: OutboxStatus;
  attemptcount: number;
  nextretryat: string | null;
  version: number;
  degradedmode: boolean;
  data: TData;
}

export interface OutboxEventRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  specVersion: '1.0';
  eventType: string;
  source: string;
  subject: string | null;
  targetUrl: string;
  dataContentType: 'application/json';
  payloadJson: string;
  payloadSha256: string;
  hmacSignature: string;
  status: OutboxStatus;
  attemptCount: number;
  nextRetryAt: string | null;
  version: number;
  degradedMode: boolean;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface EnqueueRequest {
  idempotencyKey?: string;
  eventType?: string;
  source?: string;
  subject?: string;
  targetUrl: string;
  payload: Record<string, unknown>;
}

export interface EnqueueResponse {
  id: string;
  idempotentReplay: boolean;
  event: OutboxEventRecord;
  cloudEvent: CloudEventEnvelope;
  correlationId: string;
}

export interface DispatchUpdateRequest {
  expectedVersion: number;
  status: OutboxStatus;
  httpStatus?: number;
  errorMessage?: string;
  latencyMs?: number;
}

export interface DeliveryAttemptRecord {
  id: string;
  outboxId: string;
  tenantId: string;
  attemptNumber: number;
  httpStatus: number | null;
  outcome: OutboxStatus;
  latencyMs: number;
  errorMessage: string | null;
  attemptedBy: string;
  attemptedAt: string;
}

export interface CircuitBreakerState {
  tenantId: string;
  targetKey: string;
  state: 'CLOSED' | 'OPEN' | 'HALF_OPEN';
  recentFailureCount: number;
  openedUntil: string | null;
  degradedMode: boolean;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  principalId: string;
  operation: string;
  outboxId: string | null;
  statusCode: number;
  latencyMs: number;
  payloadBytes: number;
  degradedMode: boolean;
  correlationId: string | null;
  recordedAt: string;
}

export interface OutboxSummary {
  tenantId: string;
  totalEvents: number;
  pendingCount: number;
  retryingCount: number;
  deliveredCount: number;
  deadLetteredCount: number;
  degradedCount: number;
  openCircuits: CircuitBreakerState[];
}

export interface ListOutboxResponse {
  tenantId: string;
  events: OutboxEventRecord[];
  summary: OutboxSummary;
  correlationId: string;
}

export interface GetOutboxResponse {
  event: OutboxEventRecord;
  cloudEvent: CloudEventEnvelope;
  deliveries: DeliveryAttemptRecord[];
  circuit: CircuitBreakerState;
  correlationId: string;
}

export interface DispatchOutcomeResponse {
  event: OutboxEventRecord;
  delivery: DeliveryAttemptRecord;
  circuit: CircuitBreakerState;
  correlationId: string;
}

export interface VerifySignatureResponse {
  eventId: string;
  valid: boolean;
  algorithm: 'HMAC-SHA256';
  payloadSha256: string;
  correlationId: string;
}

export interface DeleteOutboxResponse {
  deleted: boolean;
  id: string;
  correlationId: string;
}

export interface UsageLedgerResponse {
  tenantId: string;
  count: number;
  records: UsageLedgerRecord[];
  correlationId: string;
}

export interface ApiErrorResponse {
  code: R03ErrorCode | string;
  message: string;
  retryable: boolean;
  correlationId: string;
  timestamp: string;
}

export class R03CloudEventsApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly retryable: boolean;
  public readonly correlationId: string;
  public readonly retryAfterSeconds?: number;

  constructor(status: number, body: ApiErrorResponse, retryAfterSeconds?: number) {
    super(body.message || `HTTP ${status}`);
    this.name = 'R03CloudEventsApiError';
    this.status = status;
    this.code = body.code || 'UNKNOWN_ERROR';
    this.retryable = Boolean(body.retryable);
    this.correlationId = body.correlationId || '';
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

export interface R03ClientOptions {
  baseUrl: string;
  bearerToken?: string;
  apiKey?: string;
  tenantId?: string;
  useAliasPath?: boolean;
  fetchImpl?: typeof fetch;
}

export class R03CloudEventsBridgeAdapter {
  private readonly endpointBase: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly tenantId?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R03ClientOptions) {
    const trimmedBase = options.baseUrl.replace(/\/+$/, '');
    const route = options.useAliasPath
      ? R03_CLOUDEVENTS_ALIAS_BASE_PATH
      : R03_CLOUDEVENTS_PRIMARY_BASE_PATH;
    this.endpointBase = `${trimmedBase}${route}`;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.tenantId = options.tenantId;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  public async enqueue(
    request: EnqueueRequest,
    idempotencyKey?: string,
    correlationId?: string,
  ): Promise<EnqueueResponse> {
    const headers = this.buildHeaders(correlationId);
    if (idempotencyKey) {
      headers['Idempotency-Key'] = idempotencyKey;
    }
    return this.requestJson<EnqueueResponse>(this.endpointBase, {
      method: 'POST',
      headers,
      body: JSON.stringify(request),
    });
  }

  public async list(correlationId?: string): Promise<ListOutboxResponse> {
    return this.requestJson<ListOutboxResponse>(this.endpointBase, {
      method: 'GET',
      headers: this.buildHeaders(correlationId),
    });
  }

  public async getById(id: string, correlationId?: string): Promise<GetOutboxResponse> {
    return this.requestJson<GetOutboxResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: 'GET',
        headers: this.buildHeaders(correlationId),
      },
    );
  }

  public async recordDeliveryOutcome(
    id: string,
    update: DispatchUpdateRequest,
    correlationId?: string,
  ): Promise<DispatchOutcomeResponse> {
    return this.requestJson<DispatchOutcomeResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: 'PATCH',
        headers: this.buildHeaders(correlationId),
        body: JSON.stringify(update),
      },
    );
  }

  public async verifySignature(
    id: string,
    signature?: string,
    correlationId?: string,
  ): Promise<VerifySignatureResponse> {
    const headers = this.buildHeaders(correlationId);
    if (signature) {
      headers[R03_SIGNATURE_HEADER] = signature;
    }
    return this.requestJson<VerifySignatureResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}/verify`,
      {
        method: 'POST',
        headers,
        body: JSON.stringify(signature ? { signature } : {}),
      },
    );
  }

  public async deleteEvent(id: string, correlationId?: string): Promise<DeleteOutboxResponse> {
    return this.requestJson<DeleteOutboxResponse>(
      `${this.endpointBase}/${encodeURIComponent(id)}`,
      {
        method: 'DELETE',
        headers: this.buildHeaders(correlationId),
      },
    );
  }

  public async getUsage(correlationId?: string): Promise<UsageLedgerResponse> {
    return this.requestJson<UsageLedgerResponse>(`${this.endpointBase}/usage`, {
      method: 'GET',
      headers: this.buildHeaders(correlationId),
    });
  }

  public buildStreamUrl(): string {
    return `${this.endpointBase}/stream`;
  }

  public async subscribeStream(
    onEvent: (eventName: string, payload: unknown) => void,
    signal?: AbortSignal,
    correlationId?: string,
  ): Promise<void> {
    const headers = this.buildHeaders(correlationId);
    headers['Accept'] = 'text/event-stream';
    delete headers['Content-Type'];

    const res = await this.fetchImpl(this.buildStreamUrl(), {
      method: 'GET',
      headers,
      signal,
    });
    if (!res.ok) {
      await this.throwApiError(res);
    }
    if (!res.body) {
      return;
    }

    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let currentEvent = 'message';
    let currentData: string[] = [];

    while (true) {
      const { value, done } = await reader.read();
      if (done) {
        break;
      }
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split(/\r?\n/);
      buffer = lines.pop() ?? '';
      for (const line of lines) {
        if (line === '') {
          if (currentData.length > 0) {
            const raw = currentData.join('\n');
            try {
              onEvent(currentEvent, JSON.parse(raw));
            } catch {
              onEvent(currentEvent, raw);
            }
            currentEvent = 'message';
            currentData = [];
          }
          continue;
        }
        if (line.startsWith('event:')) {
          currentEvent = line.slice(6).trim();
        } else if (line.startsWith('data:')) {
          currentData.push(line.slice(5).trim());
        }
      }
    }
  }

  private buildHeaders(correlationId?: string): Record<string, string> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
    };
    if (this.bearerToken) {
      headers['Authorization'] = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    if (this.tenantId) {
      headers['X-Tenant-Id'] = this.tenantId;
    }
    if (correlationId) {
      headers['X-Correlation-Id'] = correlationId;
    }
    return headers;
  }

  private async requestJson<T>(url: string, init: RequestInit): Promise<T> {
    const response = await this.fetchImpl(url, init);
    if (!response.ok) {
      await this.throwApiError(response);
    }
    return (await response.json()) as T;
  }

  private async throwApiError(response: Response): Promise<never> {
    let parsed: ApiErrorResponse;
    try {
      parsed = (await response.json()) as ApiErrorResponse;
    } catch {
      parsed = {
        code: 'HTTP_ERROR',
        message: response.statusText || `HTTP ${response.status}`,
        retryable: response.status >= 500 || response.status === 429,
        correlationId: '',
        timestamp: new Date().toISOString(),
      };
    }
    const retryAfterHdr = response.headers.get('Retry-After');
    const retryAfterSeconds = retryAfterHdr ? Number.parseInt(retryAfterHdr, 10) : undefined;
    throw new R03CloudEventsApiError(
      response.status,
      parsed,
      Number.isFinite(retryAfterSeconds) ? retryAfterSeconds : undefined,
    );
  }
}

/**
 * Verifies a CloudEvents 1.0 HMAC-SHA256 envelope signature locally using Web Crypto
 * with constant-time byte comparison.
 */
export async function verifyCloudEventHmacSha256(
  envelope: Pick<
    CloudEventEnvelope,
    'specversion' | 'type' | 'source' | 'subject' | 'id' | 'payloadsha256' | 'hmacsignature'
  >,
  rawSecretBytes: Uint8Array,
  providedSignature?: string,
): Promise<boolean> {
  const candidate = (providedSignature ?? envelope.hmacsignature ?? '').trim().toLowerCase();
  if (!candidate) {
    return false;
  }
  const canonical = [
    envelope.specversion,
    envelope.type,
    envelope.source,
    envelope.subject ?? '',
    envelope.id,
    envelope.payloadsha256,
  ].join('\n');

  const key = await crypto.subtle.importKey(
    'raw',
    rawSecretBytes,
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign'],
  );
  const sigBuf = await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(canonical));
  const expected = Array.from(new Uint8Array(sigBuf))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  if (expected.length !== candidate.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < expected.length; i++) {
    diff |= expected.charCodeAt(i) ^ candidate.charCodeAt(i);
  }
  return diff === 0;
}
