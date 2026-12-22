/**
 * Typed TypeScript client & Stripe metering contract for R43-F20
 * (Stripe/Usage Metering & Self-Serve Billing).
 */

export const R20_BILLING_PRIMARY_PATH =
  "/api/v2/rj_stirling_pdf/stripe-usage-metering-self-serve-billing";
export const R20_BILLING_ALIAS_PATH =
  "/api/v2/rj_stirling_pdf/billing-entitlements";
export const R20_BILLING_CLOUD_EVENT_TYPE =
  "com.signet.r43.stripe_usage_metering_self_serve_billing.v1";

export type PlanTier = "FREE" | "PRO" | "ENTERPRISE";
export type BillingPeriod = "MONTHLY" | "ANNUAL" | "CUSTOM";
export type EntitlementStatus = "ACTIVE" | "OVERAGE";

export interface CreateEntitlementRequest {
  planTier: PlanTier;
  billingPeriod?: BillingPeriod;
  monthlyQuotaUnits?: number;
  hardCapEnabled?: boolean;
  stripeCustomerRef?: string | null;
  idempotencyKey?: string;
}

export interface RecordMeterUsageRequest {
  metricName: string;
  windowBucket?: string;
  unitsDelta: number;
  expectedVersion: number;
}

export interface WebhookVerifyRequest {
  payload: string;
  signatureHeader: string;
  toleranceSeconds?: number;
}

export interface BillingEntitlementRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  planTier: PlanTier;
  billingPeriod: BillingPeriod;
  monthlyQuotaUnits: number;
  consumedUnits: number;
  overageUnits: number;
  hardCapEnabled: boolean;
  entitlementStatus: EntitlementStatus;
  stripeCustomerRef: string | null;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface MeterEventRecord {
  id: string;
  entitlementId: string;
  tenantId: string;
  metricName: string;
  windowBucket: string;
  unitsDelta: number;
  overageDelta: number;
  recordedBy: string;
  recordedAt: string;
}

export interface UsageLedgerRecord {
  id: string;
  tenantId: string;
  entitlementId: string | null;
  eventType: string;
  cloudEventType: string;
  actorId: string;
  unitsDelta: number;
  payloadJson: string;
  correlationId: string;
  recordedAt: string;
}

export interface CreateEntitlementResponse {
  entitlement: BillingEntitlementRecord;
  replayed: boolean;
  correlationId: string;
}

export interface ListEntitlementsResponse {
  items: BillingEntitlementRecord[];
  count: number;
  correlationId: string;
}

export interface EntitlementDetailsResponse {
  entitlement: BillingEntitlementRecord;
  meterEvents: MeterEventRecord[];
  windowedTotals: Record<string, number>;
  correlationId: string;
}

export interface RecordMeterUsageResponse {
  entitlement: BillingEntitlementRecord;
  meterEvent: MeterEventRecord;
  windowedTotals: Record<string, number>;
  correlationId: string;
}

export interface WebhookVerificationResponse {
  valid: boolean;
  timestampEpochSeconds: number;
  reason: string;
  correlationId: string;
}

export interface DeleteEntitlementResponse {
  deleted: boolean;
  entitlementId: string;
  correlationId: string;
}

export interface ListUsageLedgerResponse {
  items: UsageLedgerRecord[];
  count: number;
  correlationId: string;
}

export interface BillingCloudEventEnvelope<T = Record<string, unknown>> {
  specversion: "1.0";
  id: string;
  source: string;
  type: typeof R20_BILLING_CLOUD_EVENT_TYPE;
  subject: string;
  time: string;
  datacontenttype: "application/json";
  tenantid: string;
  eventtype: string;
  data: T;
}

export interface BillingErrorResponse {
  code: string;
  message: string;
  retryable: boolean;
  correlationId: string;
  timestamp: string;
}

export class BillingApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly retryable: boolean;
  public readonly correlationId?: string;
  public readonly retryAfterSeconds?: number;

  constructor(
    status: number,
    payload: Partial<BillingErrorResponse>,
    retryAfterSeconds?: number
  ) {
    super(payload.message ?? `Billing API request failed with HTTP ${status}`);
    this.name = "BillingApiError";
    this.status = status;
    this.code = payload.code ?? "UNKNOWN_ERROR";
    this.retryable = Boolean(payload.retryable);
    this.correlationId = payload.correlationId;
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

export interface StripeUsageMeteringClientConfig {
  baseUrl: string;
  bearerToken?: string;
  apiKey?: string;
  basePath?: string;
  fetchImpl?: typeof fetch;
}

export class StripeUsageMeteringClient {
  private readonly baseUrl: string;
  private readonly basePath: string;
  private readonly bearerToken?: string;
  private readonly apiKey?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(config: StripeUsageMeteringClientConfig) {
    this.baseUrl = config.baseUrl.replace(/\/+$/, "");
    this.basePath = config.basePath ?? R20_BILLING_PRIMARY_PATH;
    this.bearerToken = config.bearerToken;
    this.apiKey = config.apiKey;
    this.fetchImpl = config.fetchImpl ?? fetch;
  }

  async createEntitlement(
    request: CreateEntitlementRequest,
    options?: { idempotencyKey?: string; correlationId?: string }
  ): Promise<CreateEntitlementResponse> {
    const headers: Record<string, string> = {};
    if (options?.idempotencyKey) {
      headers["Idempotency-Key"] = options.idempotencyKey;
    }
    return this.request<CreateEntitlementResponse>("POST", "", {
      body: request,
      headers,
      correlationId: options?.correlationId,
    });
  }

  async listEntitlements(options?: {
    correlationId?: string;
  }): Promise<ListEntitlementsResponse> {
    return this.request<ListEntitlementsResponse>("GET", "", {
      correlationId: options?.correlationId,
    });
  }

  async getEntitlement(
    entitlementId: string,
    options?: { correlationId?: string }
  ): Promise<EntitlementDetailsResponse> {
    return this.request<EntitlementDetailsResponse>(
      "GET",
      `/${encodeURIComponent(entitlementId)}`,
      { correlationId: options?.correlationId }
    );
  }

  async recordMeterUsage(
    entitlementId: string,
    request: RecordMeterUsageRequest,
    options?: { correlationId?: string }
  ): Promise<RecordMeterUsageResponse> {
    return this.request<RecordMeterUsageResponse>(
      "PATCH",
      `/${encodeURIComponent(entitlementId)}/meter`,
      {
        body: request,
        correlationId: options?.correlationId,
      }
    );
  }

  async verifyStripeWebhook(
    request: WebhookVerifyRequest,
    options?: { correlationId?: string }
  ): Promise<WebhookVerificationResponse> {
    return this.request<WebhookVerificationResponse>(
      "POST",
      "/webhooks/verify",
      {
        body: request,
        correlationId: options?.correlationId,
      }
    );
  }

  async deleteEntitlement(
    entitlementId: string,
    options?: { correlationId?: string }
  ): Promise<DeleteEntitlementResponse> {
    return this.request<DeleteEntitlementResponse>(
      "DELETE",
      `/${encodeURIComponent(entitlementId)}`,
      { correlationId: options?.correlationId }
    );
  }

  async listUsageLedger(options?: {
    correlationId?: string;
  }): Promise<ListUsageLedgerResponse> {
    return this.request<ListUsageLedgerResponse>("GET", "/usage", {
      correlationId: options?.correlationId,
    });
  }

  buildStreamUrl(): string {
    return `${this.baseUrl}${this.basePath}/stream`;
  }

  private async request<T>(
    method: string,
    suffix: string,
    options?: {
      body?: unknown;
      headers?: Record<string, string>;
      correlationId?: string;
    }
  ): Promise<T> {
    const headers: Record<string, string> = {
      Accept: "application/json",
      ...(options?.headers ?? {}),
    };
    if (options?.body !== undefined) {
      headers["Content-Type"] = "application/json";
    }
    if (this.bearerToken) {
      headers["Authorization"] = `Bearer ${this.bearerToken}`;
    } else if (this.apiKey) {
      headers["X-API-Key"] = this.apiKey;
    }
    if (options?.correlationId) {
      headers["X-Correlation-Id"] = options.correlationId;
    }

    const response = await this.fetchImpl(
      `${this.baseUrl}${this.basePath}${suffix}`,
      {
        method,
        headers,
        body:
          options?.body !== undefined
            ? JSON.stringify(options.body)
            : undefined,
      }
    );

    const parsed = (await response.json().catch(() => ({}))) as Partial<
      BillingErrorResponse & T
    >;

    if (!response.ok) {
      const retryAfterRaw = response.headers.get("Retry-After");
      const retryAfter =
        retryAfterRaw && /^\d+$/.test(retryAfterRaw)
          ? Number.parseInt(retryAfterRaw, 10)
          : undefined;
      throw new BillingApiError(response.status, parsed, retryAfter);
    }

    return parsed as T;
  }
}
