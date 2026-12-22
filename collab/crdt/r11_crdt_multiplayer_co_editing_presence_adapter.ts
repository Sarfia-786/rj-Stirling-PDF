/**
 * R43-F22: R11 CRDT Multiplayer Co-Editing & Presence — TypeScript Client & State-Vector Contract.
 *
 * Supports both canonical route aliases:
 *  - /api/v2/rj_stirling_pdf/r11-crdt-multiplayer-co-editing-presence
 *  - /api/v2/rj_stirling_pdf/collab-crdt
 */

export type CrdtStateVector = Record<string, number>;

export type PresenceStatus = 'ACTIVE' | 'IDLE' | 'OFFLINE' | 'LEFT';

export interface PresenceUpdate {
  editorId: string;
  displayName: string;
  pageNumber: number;
  cursorX: number;
  cursorY: number;
  colorHex?: string;
  status?: PresenceStatus;
  lastSeenAt?: string;
}

export interface CreateSnapshotRequest {
  documentId: string;
  roomName: string;
  initialStateVector?: CrdtStateVector;
  activeEditors?: PresenceUpdate[];
  idempotencyKey?: string;
}

export interface ApplyDeltaRequest {
  clientId: string;
  deltaStateVector: CrdtStateVector;
  presenceUpdates?: PresenceUpdate[];
  expectedVersion: number;
}

export interface CrdtSnapshotRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  documentId: string;
  roomName: string;
  stateVector: CrdtStateVector;
  snapshotSha256: string;
  lamportClock: number;
  activeEditors: PresenceUpdate[];
  status: 'ACTIVE' | 'DEGRADED';
  degradedMode: boolean;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CrdtDeltaRecord {
  id: string;
  snapshotId: string;
  tenantId: string;
  clientId: string;
  deltaVector: CrdtStateVector;
  lamportClock: number;
  snapshotSha256: string;
  appliedBy: string;
  appliedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  principalId: string;
  snapshotId: string | null;
  operation: string;
  deltaOpsCount: number;
  activeEditorCount: number;
  payloadBytes: number;
  eventId: string;
  recordedAt: string;
}

export interface CloudEventEnvelope<T = Record<string, unknown>> {
  specversion: '1.0';
  type: 'com.signet.r43.r11_crdt_multiplayer_co_editing_presence.v1';
  source: string;
  id: string;
  time: string;
  subject: string;
  datacontenttype: 'application/json';
  tenantid: string;
  action: string;
  data: T;
}

export interface CreateSnapshotResponse {
  snapshot: CrdtSnapshotRecord;
  replayed: boolean;
  cloudEvent: CloudEventEnvelope;
}

export interface ApplyDeltaResponse {
  snapshot: CrdtSnapshotRecord;
  delta: CrdtDeltaRecord;
  cloudEvent: CloudEventEnvelope;
}

export interface DeleteSnapshotResponse {
  id: string;
  deleted: boolean;
  cloudEvent: CloudEventEnvelope;
}

export interface CrdtApiErrorBody {
  error: string;
  message: string;
  status: number;
}

export class CrdtApiError extends Error {
  public readonly status: number;
  public readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = 'CrdtApiError';
    this.status = status;
    this.code = code;
  }
}

export const R22_CRDT_PRIMARY_PATH =
  '/api/v2/rj_stirling_pdf/r11-crdt-multiplayer-co-editing-presence';
export const R22_CRDT_ALIAS_PATH = '/api/v2/rj_stirling_pdf/collab-crdt';
export const R22_CRDT_MAX_ACTIVE_EDITORS = 25;

/**
 * Deterministic commutative, associative, and idempotent CRDT state-vector merge:
 * merged[clientId] = max(existing[clientId], incoming[clientId]).
 */
export function mergeStateVectors(
  existing: CrdtStateVector,
  incoming: CrdtStateVector,
): CrdtStateVector {
  const keys = Array.from(new Set([...Object.keys(existing), ...Object.keys(incoming)])).sort();
  const merged: CrdtStateVector = {};
  for (const key of keys) {
    const a = existing[key] ?? 0;
    const b = incoming[key] ?? 0;
    if (a < 0 || b < 0) {
      throw new Error(`Lamport clock must be non-negative for client ${key}`);
    }
    merged[key] = Math.max(a, b);
  }
  return merged;
}

/**
 * Computes the monotonic Lamport clock from a previous clock value and a merged state vector.
 */
export function computeLamportClock(previousClock: number, vector: CrdtStateVector): number {
  let maxClock = Math.max(0, previousClock);
  for (const val of Object.values(vector)) {
    if (val > maxClock) {
      maxClock = val;
    }
  }
  return maxClock;
}

export interface R11CrdtClientOptions {
  baseUrl?: string;
  routePath?: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export class R11CrdtMultiplayerClient {
  private readonly baseUrl: string;
  private readonly routePath: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R11CrdtClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    this.routePath = options.routePath ?? R22_CRDT_ALIAS_PATH;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch.bind(globalThis);
  }

  private endpoint(suffix = ''): string {
    return `${this.baseUrl}${this.routePath}${suffix}`;
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      ...(extra ?? {}),
    };
    if (this.bearerToken) {
      headers['Authorization'] = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    return headers;
  }

  private async requestJson<T>(
    method: string,
    suffix: string,
    body?: unknown,
    extraHeaders?: Record<string, string>,
  ): Promise<T> {
    const response = await this.fetchImpl(this.endpoint(suffix), {
      method,
      headers: this.buildHeaders(extraHeaders),
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    if (!response.ok) {
      let errCode = `HTTP_${response.status}`;
      let errMsg = response.statusText || 'Request failed';
      try {
        const parsed = (await response.json()) as Partial<CrdtApiErrorBody>;
        if (parsed.error) errCode = parsed.error;
        if (parsed.message) errMsg = parsed.message;
      } catch {
        // Fallback to HTTP status text
      }
      throw new CrdtApiError(response.status, errCode, errMsg);
    }
    return (await response.json()) as T;
  }

  async createSnapshot(
    request: CreateSnapshotRequest,
    idempotencyKey?: string,
  ): Promise<CreateSnapshotResponse> {
    const headers: Record<string, string> = {};
    const key = idempotencyKey ?? request.idempotencyKey;
    if (key) {
      headers['Idempotency-Key'] = key;
    }
    return this.requestJson<CreateSnapshotResponse>('POST', '', request, headers);
  }

  async listSnapshots(): Promise<{ items: CrdtSnapshotRecord[]; count: number }> {
    return this.requestJson<{ items: CrdtSnapshotRecord[]; count: number }>('GET', '');
  }

  async getSnapshot(id: string): Promise<CrdtSnapshotRecord> {
    return this.requestJson<CrdtSnapshotRecord>('GET', `/${encodeURIComponent(id)}`);
  }

  async applyDelta(id: string, request: ApplyDeltaRequest): Promise<ApplyDeltaResponse> {
    return this.requestJson<ApplyDeltaResponse>(
      'PATCH',
      `/${encodeURIComponent(id)}/delta`,
      request,
    );
  }

  async deleteSnapshot(id: string): Promise<DeleteSnapshotResponse> {
    return this.requestJson<DeleteSnapshotResponse>('DELETE', `/${encodeURIComponent(id)}`);
  }

  async listUsage(): Promise<{ items: UsageLedgerRecord[]; count: number }> {
    return this.requestJson<{ items: UsageLedgerRecord[]; count: number }>('GET', '/usage');
  }

  subscribeEvents(
    onEvent: (event: CloudEventEnvelope) => void,
    onError?: (err: Event) => void,
  ): EventSource {
    const source = new EventSource(this.endpoint('/stream'));
    source.addEventListener(
      'com.signet.r43.r11_crdt_multiplayer_co_editing_presence.v1',
      (evt: MessageEvent) => {
        const parsed = JSON.parse(evt.data) as CloudEventEnvelope;
        onEvent(parsed);
      },
    );
    if (onError) {
      source.onerror = onError;
    }
    return source;
  }
}
