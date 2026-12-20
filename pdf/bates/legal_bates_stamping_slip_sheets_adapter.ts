/**
 * TypeScript adapter for R43-F42: Legal Bates Stamping & Slip-Sheets (Part of #6).
 */

export const BATES_PRIMARY_BASE_PATH =
  "/api/v2/rj_stirling_pdf/legal-bates-stamping-slip-sheets";
export const BATES_ALIAS_BASE_PATH =
  "/api/v2/rj_stirling_pdf/bates-stamping";

export const BATES_PREFIX_REGEX = /^[A-Z0-9_-]{2,24}$/;

export type StampPosition =
  | "TOP_LEFT"
  | "TOP_RIGHT"
  | "BOTTOM_LEFT"
  | "BOTTOM_RIGHT";

export type BatesJobStatus = "QUEUED" | "STAMPED" | "VERIFIED" | "REVOKED";

export interface BatesJobRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  matterCode: string;
  batesPrefix: string;
  startNumber: number;
  pageCount: number;
  zeroPadWidth: number;
  endBatesLabel: string;
  stampPosition: StampPosition;
  includeSlipSheets: boolean;
  custodyHmac: string;
  status: BatesJobStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateBatesJobRequest {
  idempotencyKey?: string;
  matterCode: string;
  batesPrefix: string;
  startNumber: number;
  pageCount: number;
  zeroPadWidth: number;
  stampPosition?: StampPosition;
  includeSlipSheets?: boolean;
  status?: BatesJobStatus;
}

export interface UpdateBatesJobRequest {
  expectedVersion: number;
  matterCode?: string;
  batesPrefix?: string;
  startNumber?: number;
  pageCount?: number;
  zeroPadWidth?: number;
  stampPosition?: StampPosition;
  includeSlipSheets?: boolean;
  status?: BatesJobStatus;
}

export interface BatesJobListResponse {
  tenantId: string;
  count: number;
  items: BatesJobRecord[];
}

export interface BatesUsageEntry {
  id: string;
  tenantId: string;
  batesJobId: string;
  operation: string;
  actorId: string;
  idempotencyKey: string | null;
  pageCount: number;
  httpStatus: number;
  eventType: string;
  correlationId: string;
  createdAt: string;
}

export interface BatesUsageSummaryResponse {
  tenantId: string;
  totalOperations: number;
  operationsByType: Record<string, number>;
  totalPagesProcessed: number;
  recentEntries: BatesUsageEntry[];
}

export interface CloudEventEnvelope {
  specversion: "1.0";
  id: string;
  source: string;
  type: string;
  subject: string;
  time: string;
  datacontenttype: string;
  tenantid: string;
  data: Record<string, unknown>;
}

export interface LegalBatesAdapterOptions {
  baseUrl: string;
  tenantId: string;
  bearerToken?: string;
  apiKey?: string;
  useAliasPath?: boolean;
  fetchImpl?: typeof fetch;
}

export function validateBatesParameters(params: {
  batesPrefix: string;
  startNumber: number;
  pageCount: number;
  zeroPadWidth: number;
}): void {
  if (!BATES_PREFIX_REGEX.test(params.batesPrefix)) {
    throw new Error(
      "batesPrefix must match ^[A-Z0-9_-]{2,24}$"
    );
  }
  if (!Number.isInteger(params.startNumber) || params.startNumber < 1) {
    throw new Error("startNumber must be an integer >= 1");
  }
  if (
    !Number.isInteger(params.pageCount) ||
    params.pageCount < 1 ||
    params.pageCount > 50000
  ) {
    throw new Error("pageCount must be an integer between 1 and 50000");
  }
  if (
    !Number.isInteger(params.zeroPadWidth) ||
    params.zeroPadWidth < 4 ||
    params.zeroPadWidth > 12
  ) {
    throw new Error("zeroPadWidth must be an integer between 4 and 12");
  }
}

export function computeEndBatesLabel(
  batesPrefix: string,
  startNumber: number,
  pageCount: number,
  zeroPadWidth: number
): string {
  validateBatesParameters({ batesPrefix, startNumber, pageCount, zeroPadWidth });
  const endNumber = startNumber + pageCount - 1;
  return `${batesPrefix}-${String(endNumber).padStart(zeroPadWidth, "0")}`;
}

export class LegalBatesStampingAdapter {
  private readonly endpoint: string;
  private readonly tenantId: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: LegalBatesAdapterOptions) {
    const trimmedBase = options.baseUrl.replace(/\/+$/, "");
    const route = options.useAliasPath
      ? BATES_ALIAS_BASE_PATH
      : BATES_PRIMARY_BASE_PATH;
    this.endpoint = `${trimmedBase}${route}`;
    this.tenantId = options.tenantId;
    this.bearerToken = options.bearerToken;
    this.apiKey = options.apiKey;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: "application/json",
      "X-Tenant-Id": this.tenantId,
      ...extra,
    };
    if (this.bearerToken) {
      headers.Authorization = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers["X-API-Key"] = this.apiKey;
    }
    return headers;
  }

  async createJob(
    request: CreateBatesJobRequest,
    idempotencyKey?: string
  ): Promise<{ status: number; replayed: boolean; record: BatesJobRecord }> {
    validateBatesParameters(request);
    const key = idempotencyKey ?? request.idempotencyKey;
    const extra: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (key) {
      extra["Idempotency-Key"] = key;
    }
    const response = await this.fetchImpl(this.endpoint, {
      method: "POST",
      headers: this.buildHeaders(extra),
      body: JSON.stringify(request),
    });
    if (!response.ok) {
      throw new Error(`Create Bates job failed with HTTP ${response.status}`);
    }
    const record = (await response.json()) as BatesJobRecord;
    const replayed = response.headers.get("X-Idempotency-Replayed") === "true";
    return { status: response.status, replayed, record };
  }

  async listJobs(params?: {
    status?: BatesJobStatus;
    limit?: number;
    offset?: number;
  }): Promise<BatesJobListResponse> {
    const query = new URLSearchParams();
    if (params?.status) query.set("status", params.status);
    if (params?.limit !== undefined) query.set("limit", String(params.limit));
    if (params?.offset !== undefined) query.set("offset", String(params.offset));
    const url = query.toString()
      ? `${this.endpoint}?${query.toString()}`
      : this.endpoint;
    const response = await this.fetchImpl(url, {
      method: "GET",
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      throw new Error(`List Bates jobs failed with HTTP ${response.status}`);
    }
    return (await response.json()) as BatesJobListResponse;
  }

  async getJob(id: string): Promise<BatesJobRecord> {
    const response = await this.fetchImpl(
      `${this.endpoint}/${encodeURIComponent(id)}`,
      {
        method: "GET",
        headers: this.buildHeaders(),
      }
    );
    if (!response.ok) {
      throw new Error(`Get Bates job failed with HTTP ${response.status}`);
    }
    return (await response.json()) as BatesJobRecord;
  }

  async updateJob(
    id: string,
    request: UpdateBatesJobRequest
  ): Promise<BatesJobRecord> {
    const response = await this.fetchImpl(
      `${this.endpoint}/${encodeURIComponent(id)}`,
      {
        method: "PATCH",
        headers: this.buildHeaders({ "Content-Type": "application/json" }),
        body: JSON.stringify(request),
      }
    );
    if (!response.ok) {
      throw new Error(`Update Bates job failed with HTTP ${response.status}`);
    }
    return (await response.json()) as BatesJobRecord;
  }

  async deleteJob(id: string): Promise<void> {
    const response = await this.fetchImpl(
      `${this.endpoint}/${encodeURIComponent(id)}`,
      {
        method: "DELETE",
        headers: this.buildHeaders(),
      }
    );
    if (!response.ok && response.status !== 204) {
      throw new Error(`Delete Bates job failed with HTTP ${response.status}`);
    }
  }

  async getUsage(limit?: number): Promise<BatesUsageSummaryResponse> {
    const suffix =
      limit !== undefined ? `/usage?limit=${encodeURIComponent(String(limit))}` : "/usage";
    const response = await this.fetchImpl(`${this.endpoint}${suffix}`, {
      method: "GET",
      headers: this.buildHeaders(),
    });
    if (!response.ok) {
      throw new Error(`Get Bates usage failed with HTTP ${response.status}`);
    }
    return (await response.json()) as BatesUsageSummaryResponse;
  }

  getEventStreamUrl(): string {
    return `${this.endpoint}/events`;
  }
}
