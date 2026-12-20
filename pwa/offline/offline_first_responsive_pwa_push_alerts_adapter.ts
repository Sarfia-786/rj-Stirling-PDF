/**
 * R43-F34: Offline-First Responsive PWA & Push Alerts Client Adapter.
 *
 * Provides typed CRUD, offline-first mutation queuing with deterministic Idempotency-Key replay,
 * optimistic locking via ETag / expectedVersion, usage ledger retrieval, CloudEvents 1.0 SSE
 * streaming, and Web Push / Service Worker registration helpers.
 */

export const R34_PWA_PRIMARY_BASE_PATH =
  '/api/v2/rj_stirling_pdf/offline-first-responsive-pwa-push-alerts';
export const R34_PWA_ALIAS_BASE_PATH = '/api/v2/rj_stirling_pdf/pwa-push';
export const R34_PWA_CLOUD_EVENT_TYPE =
  'com.signet.r43.offline_first_responsive_pwa_push_alerts.v1';

export type CacheStrategy =
  | 'CACHE_FIRST'
  | 'NETWORK_FIRST'
  | 'STALE_WHILE_REVALIDATE';

export type SubscriptionStatus = 'ACTIVE' | 'PAUSED' | 'REVOKED';

export interface PwaSubscriptionRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  deviceId: string;
  endpointUrl: string;
  vapidKeySha256: string;
  cacheStrategy: CacheStrategy;
  offlineQuotaMb: number;
  alertChannels: string[];
  status: SubscriptionStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreatePwaSubscriptionInput {
  deviceId: string;
  endpointUrl: string;
  vapidPublicKey: string;
  cacheStrategy: CacheStrategy;
  offlineQuotaMb: number;
  alertChannels?: string[];
  idempotencyKey?: string;
}

export interface UpdatePwaSubscriptionInput {
  expectedVersion: number;
  endpointUrl?: string;
  vapidPublicKey?: string;
  cacheStrategy?: CacheStrategy;
  offlineQuotaMb?: number;
  alertChannels?: string[];
  status?: SubscriptionStatus;
}

export interface PwaListResponse {
  tenantId: string;
  count: number;
  items: PwaSubscriptionRecord[];
}

export interface UsageLedgerEntry {
  id: string;
  tenantId: string;
  subscriptionId: string | null;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  offlineQuotaMb: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface PwaUsageSummary {
  tenantId: string;
  totalSubscriptions: number;
  activeSubscriptions: number;
  totalOfflineQuotaMb: number;
  totalOperations: number;
  operationsByType: Record<string, number>;
  recentLedger: UsageLedgerEntry[];
  generatedAt: string;
}

export interface CloudEventEnvelope {
  specversion: '1.0';
  id: string;
  source: string;
  type: typeof R34_PWA_CLOUD_EVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: string;
  tenantid: string;
  correlationid: string;
  data: Record<string, unknown>;
}

export interface OfflineQueuedMutation {
  queueId: string;
  method: 'POST' | 'PATCH' | 'DELETE';
  pathSuffix: string;
  idempotencyKey: string;
  ifMatch?: string;
  body?: unknown;
  enqueuedAt: string;
}

export interface R34PwaAdapterConfig {
  baseUrl?: string;
  useShortAlias?: boolean;
  tenantId: string;
  getAuthToken: () => string | Promise<string>;
  fetchImpl?: typeof fetch;
  storageKey?: string;
}

const VALID_STRATEGIES: ReadonlySet<string> = new Set([
  'CACHE_FIRST',
  'NETWORK_FIRST',
  'STALE_WHILE_REVALIDATE',
]);

export function validateCreateInput(input: CreatePwaSubscriptionInput): void {
  if (!input.deviceId || !input.deviceId.trim()) {
    throw new Error('deviceId is required');
  }
  let parsed: URL;
  try {
    parsed = new URL(input.endpointUrl);
  } catch {
    throw new Error('endpointUrl must be a valid HTTPS URL');
  }
  if (parsed.protocol !== 'https:') {
    throw new Error('endpointUrl must use https://');
  }
  const host = parsed.hostname.toLowerCase();
  if (
    host === 'localhost' ||
    host.endsWith('.localhost') ||
    host.endsWith('.local') ||
    host.endsWith('.internal') ||
    host === '127.0.0.1' ||
    host === '::1' ||
    host === '0.0.0.0'
  ) {
    throw new Error('endpointUrl must not target localhost or internal addresses');
  }
  if (!input.vapidPublicKey || input.vapidPublicKey.trim().length < 16) {
    throw new Error('vapidPublicKey must be at least 16 characters');
  }
  if (!VALID_STRATEGIES.has(input.cacheStrategy)) {
    throw new Error(
      'cacheStrategy must be CACHE_FIRST, NETWORK_FIRST, or STALE_WHILE_REVALIDATE',
    );
  }
  if (
    !Number.isInteger(input.offlineQuotaMb) ||
    input.offlineQuotaMb < 10 ||
    input.offlineQuotaMb > 2048
  ) {
    throw new Error('offlineQuotaMb must be an integer between 10 and 2048');
  }
}

export class OfflineFirstResponsivePwaPushAlertsAdapter {
  private readonly basePath: string;
  private readonly tenantId: string;
  private readonly getAuthToken: () => string | Promise<string>;
  private readonly fetchImpl: typeof fetch;
  private readonly storageKey: string;
  private memoryQueue: OfflineQueuedMutation[] = [];

  constructor(config: R34PwaAdapterConfig) {
    const origin = (config.baseUrl ?? '').replace(/\/+$/, '');
    const route = config.useShortAlias
      ? R34_PWA_ALIAS_BASE_PATH
      : R34_PWA_PRIMARY_BASE_PATH;
    this.basePath = `${origin}${route}`;
    this.tenantId = config.tenantId;
    this.getAuthToken = config.getAuthToken;
    this.fetchImpl = config.fetchImpl ?? globalThis.fetch.bind(globalThis);
    this.storageKey =
      config.storageKey ?? `stirling_r34_pwa_offline_queue_${config.tenantId}`;
  }

  async createSubscription(
    input: CreatePwaSubscriptionInput,
  ): Promise<{ record?: PwaSubscriptionRecord; queued?: OfflineQueuedMutation; replayed?: boolean }> {
    validateCreateInput(input);
    const idempotencyKey =
      input.idempotencyKey?.trim() || this.generateIdempotencyKey('create');
    const payload = {
      deviceId: input.deviceId.trim(),
      endpointUrl: input.endpointUrl.trim(),
      vapidPublicKey: input.vapidPublicKey.trim(),
      cacheStrategy: input.cacheStrategy,
      offlineQuotaMb: input.offlineQuotaMb,
      alertChannels: input.alertChannels ?? ['JOB_COMPLETE'],
    };

    if (this.isOffline()) {
      const queued = this.enqueueMutation({
        method: 'POST',
        pathSuffix: '',
        idempotencyKey,
        body: payload,
      });
      return { queued };
    }

    try {
      const response = await this.sendJson('POST', '', payload, {
        'Idempotency-Key': idempotencyKey,
      });
      const record = (await response.json()) as PwaSubscriptionRecord;
      const replayed = response.headers.get('X-Idempotency-Replayed') === 'true';
      return { record, replayed };
    } catch (err) {
      if (this.isTransientNetworkError(err)) {
        const queued = this.enqueueMutation({
          method: 'POST',
          pathSuffix: '',
          idempotencyKey,
          body: payload,
        });
        return { queued };
      }
      throw err;
    }
  }

  async listSubscriptions(params?: {
    status?: SubscriptionStatus;
    limit?: number;
    offset?: number;
  }): Promise<PwaListResponse> {
    const query = new URLSearchParams();
    if (params?.status) query.set('status', params.status);
    if (params?.limit !== undefined) query.set('limit', String(params.limit));
    if (params?.offset !== undefined) query.set('offset', String(params.offset));
    const suffix = query.toString() ? `?${query.toString()}` : '';
    const response = await this.sendJson('GET', suffix);
    return (await response.json()) as PwaListResponse;
  }

  async getSubscription(id: string): Promise<PwaSubscriptionRecord> {
    const response = await this.sendJson('GET', `/${encodeURIComponent(id)}`);
    return (await response.json()) as PwaSubscriptionRecord;
  }

  async updateSubscription(
    id: string,
    input: UpdatePwaSubscriptionInput,
  ): Promise<{ record?: PwaSubscriptionRecord; queued?: OfflineQueuedMutation }> {
    const pathSuffix = `/${encodeURIComponent(id)}`;
    const ifMatch = `"${input.expectedVersion}"`;
    if (this.isOffline()) {
      const queued = this.enqueueMutation({
        method: 'PATCH',
        pathSuffix,
        idempotencyKey: this.generateIdempotencyKey('patch'),
        ifMatch,
        body: input,
      });
      return { queued };
    }
    const response = await this.sendJson('PATCH', pathSuffix, input, {
      'If-Match': ifMatch,
    });
    return { record: (await response.json()) as PwaSubscriptionRecord };
  }

  async deleteSubscription(
    id: string,
  ): Promise<{ deleted: boolean; id: string; tenantId?: string; queued?: OfflineQueuedMutation }> {
    const pathSuffix = `/${encodeURIComponent(id)}`;
    if (this.isOffline()) {
      const queued = this.enqueueMutation({
        method: 'DELETE',
        pathSuffix,
        idempotencyKey: this.generateIdempotencyKey('delete'),
      });
      return { deleted: false, id, queued };
    }
    const response = await this.sendJson('DELETE', pathSuffix);
    return (await response.json()) as { deleted: boolean; id: string; tenantId: string };
  }

  async getUsage(limit = 50): Promise<PwaUsageSummary> {
    const response = await this.sendJson('GET', `/usage?limit=${encodeURIComponent(String(limit))}`);
    return (await response.json()) as PwaUsageSummary;
  }

  async syncPendingMutations(): Promise<{ synced: number; remaining: number }> {
    const queue = this.loadQueue();
    if (queue.length === 0 || this.isOffline()) {
      return { synced: 0, remaining: queue.length };
    }
    let synced = 0;
    const remaining: OfflineQueuedMutation[] = [];

    for (let i = 0; i < queue.length; i += 1) {
      const item = queue[i];
      try {
        const extraHeaders: Record<string, string> = {
          'Idempotency-Key': item.idempotencyKey,
        };
        if (item.ifMatch) {
          extraHeaders['If-Match'] = item.ifMatch;
        }
        await this.sendJson(item.method, item.pathSuffix, item.body, extraHeaders);
        synced += 1;
      } catch (err) {
        if (this.isTransientNetworkError(err)) {
          remaining.push(...queue.slice(i));
          break;
        }
        // Drop permanently rejected mutations (e.g. 400/409) after surfacing error
        throw err;
      }
    }

    this.saveQueue(remaining);
    return { synced, remaining: remaining.length };
  }

  getPendingQueue(): OfflineQueuedMutation[] {
    return [...this.loadQueue()];
  }

  subscribeToStream(
    onEvent: (event: CloudEventEnvelope) => void,
    onError?: (err: unknown) => void,
  ): () => void {
    if (typeof EventSource === 'undefined') {
      return () => {};
    }
    const source = new EventSource(`${this.basePath}/stream`, {
      withCredentials: true,
    });
    const listener = (msg: MessageEvent<string>) => {
      try {
        const parsed = JSON.parse(msg.data) as CloudEventEnvelope;
        onEvent(parsed);
      } catch (err) {
        onError?.(err);
      }
    };
    source.addEventListener(R34_PWA_CLOUD_EVENT_TYPE, listener as EventListener);
    source.onerror = (err) => onError?.(err);
    return () => {
      source.removeEventListener(R34_PWA_CLOUD_EVENT_TYPE, listener as EventListener);
      source.close();
    };
  }

  async registerServiceWorkerAndPush(
    serviceWorkerPath: string,
    vapidPublicKey: string,
    deviceId: string,
    cacheStrategy: CacheStrategy = 'STALE_WHILE_REVALIDATE',
    offlineQuotaMb = 256,
    alertChannels: string[] = ['JOB_COMPLETE', 'OFFLINE_SYNC'],
  ): Promise<{ record?: PwaSubscriptionRecord; queued?: OfflineQueuedMutation }> {
    if (typeof navigator === 'undefined' || !('serviceWorker' in navigator)) {
      throw new Error('Service Worker API is unavailable in this environment');
    }
    const registration = await navigator.serviceWorker.register(serviceWorkerPath);
    const existing = await registration.pushManager.getSubscription();
    const pushSub =
      existing ??
      (await registration.pushManager.subscribe({
        userVisibleOnly: true,
        applicationServerKey: vapidPublicKey,
      }));
    return this.createSubscription({
      deviceId,
      endpointUrl: pushSub.endpoint,
      vapidPublicKey,
      cacheStrategy,
      offlineQuotaMb,
      alertChannels,
    });
  }

  private async sendJson(
    method: 'GET' | 'POST' | 'PATCH' | 'DELETE',
    pathSuffix: string,
    body?: unknown,
    extraHeaders?: Record<string, string>,
  ): Promise<Response> {
    const token = await this.getAuthToken();
    const headers: Record<string, string> = {
      Accept: 'application/json',
      Authorization: `Bearer ${token}`,
      'X-Tenant-Id': this.tenantId,
      ...extraHeaders,
    };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    const response = await this.fetchImpl(`${this.basePath}${pathSuffix}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    if (!response.ok) {
      let detail = `HTTP ${response.status}`;
      try {
        const errJson = (await response.json()) as { code?: string; message?: string };
        if (errJson.code || errJson.message) {
          detail = `${errJson.code ?? 'ERROR'}: ${errJson.message ?? response.statusText}`;
        }
      } catch {
        // Ignore non-JSON error payloads
      }
      throw new Error(detail);
    }
    return response;
  }

  private enqueueMutation(
    partial: Omit<OfflineQueuedMutation, 'queueId' | 'enqueuedAt'>,
  ): OfflineQueuedMutation {
    const entry: OfflineQueuedMutation = {
      ...partial,
      queueId: this.generateIdempotencyKey('q'),
      enqueuedAt: new Date().toISOString(),
    };
    const queue = this.loadQueue();
    queue.push(entry);
    this.saveQueue(queue);
    return entry;
  }

  private loadQueue(): OfflineQueuedMutation[] {
    if (typeof localStorage !== 'undefined') {
      try {
        const raw = localStorage.getItem(this.storageKey);
        if (raw) {
          return JSON.parse(raw) as OfflineQueuedMutation[];
        }
      } catch {
        // Fall back to in-memory queue
      }
    }
    return this.memoryQueue;
  }

  private saveQueue(queue: OfflineQueuedMutation[]): void {
    this.memoryQueue = queue;
    if (typeof localStorage !== 'undefined') {
      try {
        localStorage.setItem(this.storageKey, JSON.stringify(queue));
      } catch {
        // Ignore storage quota errors
      }
    }
  }

  private isOffline(): boolean {
    return typeof navigator !== 'undefined' && navigator.onLine === false;
  }

  private isTransientNetworkError(err: unknown): boolean {
    return err instanceof TypeError;
  }

  private generateIdempotencyKey(prefix: string): string {
    const rand =
      typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
        ? crypto.randomUUID()
        : `${Date.now()}_${Math.random().toString(36).slice(2, 10)}`;
    return `r34_${prefix}_${rand}`;
  }
}
