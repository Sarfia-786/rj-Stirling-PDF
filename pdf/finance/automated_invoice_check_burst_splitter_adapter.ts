/**
 * Client adapter for R43-F72 (Automated Invoice/Check Burst Splitter).
 * Dual-route backend:
 *  - /api/v2/rj_stirling_pdf/automated-invoice-check-burst-splitter
 *  - /api/v2/rj_stirling_pdf/burst-splitter
 */

export type BurstSplitDocumentClass =
  | "INVOICE"
  | "CHECK_BATCH"
  | "REMITTANCE"
  | "STATEMENT";

export type BurstSplitTrigger =
  | "BARCODE_QR"
  | "REGEX_ANCHOR"
  | "FIXED_PAGE_COUNT"
  | "MICR_LINE";

export type BurstSplitRuleStatus =
  | "DRAFT"
  | "ACTIVE"
  | "COMPLETED"
  | "ARCHIVED";

export interface BurstSplitRuleRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  ruleName: string;
  documentClass: BurstSplitDocumentClass;
  splitTrigger: BurstSplitTrigger;
  maxPagesPerBurst: number;
  extractVendorKey: boolean;
  splitHmac: string;
  status: BurstSplitRuleStatus;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateBurstSplitRuleRequest {
  idempotencyKey?: string;
  ruleName: string;
  documentClass: BurstSplitDocumentClass;
  splitTrigger: BurstSplitTrigger;
  maxPagesPerBurst: number;
  extractVendorKey?: boolean;
  status?: BurstSplitRuleStatus;
}

export interface UpdateBurstSplitRuleRequest {
  expectedVersion: number;
  ruleName?: string;
  documentClass?: BurstSplitDocumentClass;
  splitTrigger?: BurstSplitTrigger;
  maxPagesPerBurst?: number;
  extractVendorKey?: boolean;
  status?: BurstSplitRuleStatus;
}

export interface BurstSplitAdapterOptions {
  baseUrl?: string;
  tenantId: string;
  bearerToken: string;
  fetchImpl?: typeof fetch;
}

export const R72_PRIMARY_PATH =
  "/api/v2/rj_stirling_pdf/automated-invoice-check-burst-splitter";
export const R72_ALIAS_PATH = "/api/v2/rj_stirling_pdf/burst-splitter";

export class AutomatedInvoiceCheckBurstSplitterAdapter {
  private readonly baseUrl: string;
  private readonly tenantId: string;
  private readonly bearerToken: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: BurstSplitAdapterOptions) {
    this.baseUrl = (options.baseUrl ?? "").replace(/\/+$/, "");
    this.tenantId = options.tenantId;
    this.bearerToken = options.bearerToken;
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private headers(idempotencyKey?: string): Record<string, string> {
    const out: Record<string, string> = {
      Authorization: `Bearer ${this.bearerToken}`,
      "X-Tenant-Id": this.tenantId,
      "Content-Type": "application/json",
    };
    if (idempotencyKey) {
      out["Idempotency-Key"] = idempotencyKey;
    }
    return out;
  }

  async createRule(
    payload: CreateBurstSplitRuleRequest,
    idempotencyKey: string
  ): Promise<BurstSplitRuleRecord> {
    const res = await this.fetchImpl(`${this.baseUrl}${R72_PRIMARY_PATH}`, {
      method: "POST",
      headers: this.headers(idempotencyKey),
      body: JSON.stringify(payload),
    });
    if (!res.ok) {
      throw new Error(`Failed to create burst split rule: HTTP ${res.status}`);
    }
    return (await res.json()) as BurstSplitRuleRecord;
  }

  async listRules(status?: BurstSplitRuleStatus): Promise<{
    tenantId: string;
    count: number;
    items: BurstSplitRuleRecord[];
  }> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : "";
    const res = await this.fetchImpl(`${this.baseUrl}${R72_ALIAS_PATH}${qs}`, {
      method: "GET",
      headers: this.headers(),
    });
    if (!res.ok) {
      throw new Error(`Failed to list burst split rules: HTTP ${res.status}`);
    }
    return (await res.json()) as {
      tenantId: string;
      count: number;
      items: BurstSplitRuleRecord[];
    };
  }

  async getRule(id: string): Promise<BurstSplitRuleRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R72_ALIAS_PATH}/${encodeURIComponent(id)}`,
      {
        method: "GET",
        headers: this.headers(),
      }
    );
    if (!res.ok) {
      throw new Error(`Failed to fetch burst split rule: HTTP ${res.status}`);
    }
    return (await res.json()) as BurstSplitRuleRecord;
  }

  async updateRule(
    id: string,
    payload: UpdateBurstSplitRuleRequest
  ): Promise<BurstSplitRuleRecord> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R72_ALIAS_PATH}/${encodeURIComponent(id)}`,
      {
        method: "PATCH",
        headers: this.headers(),
        body: JSON.stringify(payload),
      }
    );
    if (!res.ok) {
      throw new Error(`Failed to update burst split rule: HTTP ${res.status}`);
    }
    return (await res.json()) as BurstSplitRuleRecord;
  }

  async deleteRule(id: string): Promise<void> {
    const res = await this.fetchImpl(
      `${this.baseUrl}${R72_ALIAS_PATH}/${encodeURIComponent(id)}`,
      {
        method: "DELETE",
        headers: this.headers(),
      }
    );
    if (!res.ok) {
      throw new Error(`Failed to delete burst split rule: HTTP ${res.status}`);
    }
  }
}
