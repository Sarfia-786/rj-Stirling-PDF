/**
 * Typed TypeScript client & deterministic partition routing contract for
 * R43-F17 Postgres / Object-Store Partitioning & Backup.
 */

export const R17_STORAGE_PRIMARY_BASE_PATH =
  '/api/v2/rj_stirling_pdf/postgres-object-store-partitioning-backup';

export const R17_STORAGE_ALIAS_BASE_PATH =
  '/api/v2/rj_stirling_pdf/storage-partitions';

export const R17_CLOUDEVENT_TYPE =
  'com.signet.r43.postgres_object_store_partitioning_backup.v1';

export type StorageTier = 'HOT' | 'WARM' | 'COLD' | 'ARCHIVE';
export type BackupStatus = 'PENDING' | 'VERIFIED' | 'FAILED' | 'DEGRADED';

export interface CreatePartitionRequest {
  logicalTable: string;
  shardCount?: number;
  timeRangeKey: string;
  storageTier?: StorageTier;
  retentionDays?: number;
  backupManifest?: string;
  backupChecksumSha256?: string;
  snapshotUri?: string;
  bytesWritten?: number;
  idempotencyKey?: string;
}

export interface UpdateBackupRequest {
  expectedVersion: number;
  backupStatus: BackupStatus;
  backupManifest?: string;
  backupChecksumSha256?: string;
  snapshotUri?: string;
  bytesWritten?: number;
}

export interface StoragePartitionRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  logicalTable: string;
  shardCount: number;
  partitionBucket: number;
  timeRangeKey: string;
  storageTier: StorageTier;
  backupChecksumSha256: string;
  retentionDays: number;
  backupStatus: BackupStatus;
  degradedMode: boolean;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface BackupSnapshotRecord {
  id: string;
  partitionId: string;
  tenantId: string;
  snapshotUri: string;
  backupChecksumSha256: string;
  verified: boolean;
  backupStatus: BackupStatus;
  bytesWritten: number;
  recordedBy: string;
  recordedAt: string;
}

export interface PartitionRouteResolution {
  tenantId: string;
  logicalTable: string;
  shardCount: number;
  partitionBucket: number;
  timeRangeKey: string;
  physicalPartitionName: string;
  objectStorePrefix: string;
  tenantHashSha256: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  partitionId: string | null;
  operation: string;
  principalId: string;
  latencyMs: number;
  statusCode: number;
  degradedMode: boolean;
  correlationId: string;
  eventId: string;
  recordedAt: string;
}

export interface CloudEventEnvelope {
  specversion: '1.0';
  id: string;
  source: string;
  type: typeof R17_CLOUDEVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: 'application/json';
  data: Record<string, unknown>;
}

export interface CreatePartitionResponse {
  partition: StoragePartitionRecord;
  initialBackup: BackupSnapshotRecord;
  route: PartitionRouteResolution;
  event: CloudEventEnvelope;
  replayed: boolean;
  latencyMs: number;
  correlationId: string;
}

export interface ListPartitionsResponse {
  tenantId: string;
  count: number;
  degradedMode: boolean;
  partitions: StoragePartitionRecord[];
  correlationId: string;
}

export interface GetPartitionResponse {
  partition: StoragePartitionRecord;
  backups: BackupSnapshotRecord[];
  route: PartitionRouteResolution;
  latencyMs: number;
  correlationId: string;
}

export interface UpdateBackupResponse {
  partition: StoragePartitionRecord;
  backupSnapshot: BackupSnapshotRecord;
  event: CloudEventEnvelope;
  latencyMs: number;
  correlationId: string;
}

export interface DeletePartitionResponse {
  deletedPartitionId: string;
  deletedBackupCount: number;
  event: CloudEventEnvelope;
  latencyMs: number;
  correlationId: string;
}

export interface UsageLedgerResponse {
  tenantId: string;
  count: number;
  entries: UsageLedgerRecord[];
  correlationId: string;
}

export interface PartitionApiErrorPayload {
  code: string;
  message: string;
  retryable: boolean;
  correlationId: string;
  timestamp: string;
}

export class PartitionApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly retryable: boolean;
  public readonly correlationId: string;

  constructor(status: number, payload: PartitionApiErrorPayload) {
    super(payload.message);
    this.name = 'PartitionApiError';
    this.status = status;
    this.code = payload.code;
    this.retryable = payload.retryable;
    this.correlationId = payload.correlationId;
  }
}

const TIME_RANGE_REGEX = /^\d{4}-(0[1-9]|1[0-2])$/;
const LOGICAL_TABLE_REGEX = /^[a-z][a-z0-9_]{1,63}$/;

export function isValidTimeRangeKey(value: string): boolean {
  return TIME_RANGE_REGEX.test(value.trim());
}

export function isValidLogicalTable(value: string): boolean {
  return LOGICAL_TABLE_REGEX.test(value.trim().toLowerCase());
}

/**
 * Deterministic SHA-256 tenant-hash partition route resolver matching the Java backend:
 * partitionBucket = floorMod(int32BigEndian(SHA-256(tenantId)[0..3]), shardCount).
 */
export async function resolvePartitionRouteSha256(
  tenantId: string,
  logicalTable: string,
  timeRangeKey: string,
  shardCount: number
): Promise<PartitionRouteResolution> {
  const cleanTenant = tenantId.trim();
  const cleanTable = logicalTable.trim().toLowerCase();
  const cleanRange = timeRangeKey.trim();

  if (!cleanTenant) {
    throw new Error('tenantId must not be blank');
  }
  if (!isValidLogicalTable(cleanTable)) {
    throw new Error('logicalTable must match ^[a-z][a-z0-9_]{1,63}$');
  }
  if (!isValidTimeRangeKey(cleanRange)) {
    throw new Error('timeRangeKey must match YYYY-MM with month 01-12');
  }
  if (!Number.isInteger(shardCount) || shardCount < 1 || shardCount > 1024) {
    throw new Error('shardCount must be an integer between 1 and 1024');
  }

  const encoded = new TextEncoder().encode(cleanTenant);
  const digestBuffer = await crypto.subtle.digest('SHA-256', encoded);
  const digestBytes = new Uint8Array(digestBuffer);
  const view = new DataView(digestBuffer);
  const sha256Int = view.getInt32(0, false);
  const partitionBucket = ((sha256Int % shardCount) + shardCount) % shardCount;
  const tenantHashSha256 = Array.from(digestBytes)
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  const bucketPadded = String(partitionBucket).padStart(3, '0');
  const physicalPartitionName = `${cleanTable}_p${bucketPadded}_${cleanRange.replace('-', '_')}`;
  const objectStorePrefix = `s3://stirling-backups/${cleanTenant}/${cleanTable}/bucket-${bucketPadded}/${cleanRange}`;

  return {
    tenantId: cleanTenant,
    logicalTable: cleanTable,
    shardCount,
    partitionBucket,
    timeRangeKey: cleanRange,
    physicalPartitionName,
    objectStorePrefix,
    tenantHashSha256,
  };
}

export interface R17StorageClientOptions {
  baseUrl?: string;
  basePath?: string;
  bearerToken?: string;
  apiKey?: string;
  fetchImpl?: typeof fetch;
}

export class R17StoragePartitionClient {
  private readonly baseUrl: string;
  private readonly basePath: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: R17StorageClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? '').replace(/\/+$/, '');
    this.basePath = options.basePath ?? R17_STORAGE_PRIMARY_BASE_PATH;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  async createPartition(
    request: CreatePartitionRequest,
    idempotencyKey?: string
  ): Promise<CreatePartitionResponse> {
    const extraHeaders: Record<string, string> = {};
    if (idempotencyKey) {
      extraHeaders['Idempotency-Key'] = idempotencyKey;
    }
    return this.request<CreatePartitionResponse>('', {
      method: 'POST',
      headers: extraHeaders,
      body: JSON.stringify(request),
    });
  }

  async listPartitions(): Promise<ListPartitionsResponse> {
    return this.request<ListPartitionsResponse>('', { method: 'GET' });
  }

  async getPartition(partitionId: string): Promise<GetPartitionResponse> {
    return this.request<GetPartitionResponse>(`/${encodeURIComponent(partitionId)}`, {
      method: 'GET',
    });
  }

  async recordBackupOutcome(
    partitionId: string,
    request: UpdateBackupRequest
  ): Promise<UpdateBackupResponse> {
    return this.request<UpdateBackupResponse>(`/${encodeURIComponent(partitionId)}`, {
      method: 'PATCH',
      body: JSON.stringify(request),
    });
  }

  async deletePartition(partitionId: string): Promise<DeletePartitionResponse> {
    return this.request<DeletePartitionResponse>(`/${encodeURIComponent(partitionId)}`, {
      method: 'DELETE',
    });
  }

  async listUsageLedger(): Promise<UsageLedgerResponse> {
    return this.request<UsageLedgerResponse>('/usage', { method: 'GET' });
  }

  buildStreamUrl(): string {
    return `${this.baseUrl}${this.basePath}/stream`;
  }

  private async request<T>(suffix: string, init: RequestInit): Promise<T> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      ...(init.body ? { 'Content-Type': 'application/json' } : {}),
      ...(this.bearerToken ? { Authorization: `Bearer ${this.bearerToken}` } : {}),
      ...(this.apiKey ? { 'X-API-Key': this.apiKey } : {}),
      ...((init.headers as Record<string, string> | undefined) ?? {}),
    };

    const response = await this.fetchImpl(`${this.baseUrl}${this.basePath}${suffix}`, {
      ...init,
      headers,
    });

    const json = (await response.json()) as unknown;
    if (!response.ok) {
      throw new PartitionApiError(response.status, json as PartitionApiErrorPayload);
    }
    return json as T;
  }
}
