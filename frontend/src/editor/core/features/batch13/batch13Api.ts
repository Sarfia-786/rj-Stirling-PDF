export interface Batch13AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch13UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch13ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch13FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch13FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch13UsageMetrics {
  resource?: string;
  tenantId?: string;
  totalRecords?: number;
  activeRecords?: number;
  requestsLastHour?: number;
  quotaLimit?: number;
  degraded?: boolean;
  updatedAt?: string;
  [key: string]: unknown;
}

// R61: R03 CloudEvents & Webhook Pipeline
export interface WebhookPipelineRecord {
  id: string;
  pipelineName: string;
  eventFormat: string;
  targetEndpointUrl: string;
  maxRetryAttempts: number;
  deadLetterEnabled: boolean;
  hmacSigningEnabled: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface WebhookPipelineCreateInput {
  pipelineName: string;
  eventFormat: string;
  targetEndpointUrl: string;
  maxRetryAttempts: number;
  deadLetterEnabled: boolean;
  hmacSigningEnabled: boolean;
  status?: string;
}

export interface WebhookPipelineUpdateInput {
  expectedVersion: number;
  pipelineName?: string;
  eventFormat?: string;
  targetEndpointUrl?: string;
  maxRetryAttempts?: number;
  deadLetterEnabled?: boolean;
  hmacSigningEnabled?: boolean;
  status?: string;
}

// R62: Accessibility Tag Tree Editor (WCAG)
export interface WcagTagTreeRecord {
  id: string;
  documentName: string;
  complianceProfile: string;
  tagNodeCount: number;
  autoAltTextEnabled: boolean;
  enforceReadingOrder: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface WcagTagTreeCreateInput {
  documentName: string;
  complianceProfile: string;
  tagNodeCount: number;
  autoAltTextEnabled: boolean;
  enforceReadingOrder: boolean;
  status?: string;
}

export interface WcagTagTreeUpdateInput {
  expectedVersion: number;
  documentName?: string;
  complianceProfile?: string;
  tagNodeCount?: number;
  autoAltTextEnabled?: boolean;
  enforceReadingOrder?: boolean;
  status?: string;
}

// R63: Portfolio & Closing-Binder Assembler
export interface ClosingBinderRecord {
  id: string;
  binderName: string;
  assemblyMode: string;
  documentCount: number;
  generateIndexToc: boolean;
  includeCoverTabs: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface ClosingBinderCreateInput {
  binderName: string;
  assemblyMode: string;
  documentCount: number;
  generateIndexToc: boolean;
  includeCoverTabs: boolean;
  status?: string;
}

export interface ClosingBinderUpdateInput {
  expectedVersion: number;
  binderName?: string;
  assemblyMode?: string;
  documentCount?: number;
  generateIndexToc?: boolean;
  includeCoverTabs?: boolean;
  status?: string;
}

// R64: High-Throughput Async gRPC/S3 API
export interface AsyncGrpcRecord {
  id: string;
  channelName: string;
  protocolProfile: string;
  maxConcurrency: number;
  enablePresignedS3: boolean;
  strictBackpressure: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface AsyncGrpcCreateInput {
  channelName: string;
  protocolProfile: string;
  maxConcurrency: number;
  enablePresignedS3: boolean;
  strictBackpressure: boolean;
  status?: string;
}

export interface AsyncGrpcUpdateInput {
  expectedVersion: number;
  channelName?: string;
  protocolProfile?: string;
  maxConcurrency?: number;
  enablePresignedS3?: boolean;
  strictBackpressure?: boolean;
  status?: string;
}

// R65: R07 Usage Metering & FinOps Telemetry
export interface FinOpsTelemetryRecord {
  id: string;
  meterName: string;
  billingDimension: string;
  monthlyQuotaUnits: number;
  enforceSoftCapAlert: boolean;
  exportOtelMetrics: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface FinOpsTelemetryCreateInput {
  meterName: string;
  billingDimension: string;
  monthlyQuotaUnits: number;
  enforceSoftCapAlert: boolean;
  exportOtelMetrics: boolean;
  status?: string;
}

export interface FinOpsTelemetryUpdateInput {
  expectedVersion: number;
  meterName?: string;
  billingDimension?: string;
  monthlyQuotaUnits?: number;
  enforceSoftCapAlert?: boolean;
  exportOtelMetrics?: boolean;
  status?: string;
}

export const R61_ENDPOINT = "/api/v2/rj_stirling_pdf/webhook-pipeline";
export const R62_ENDPOINT = "/api/v2/rj_stirling_pdf/wcag-tag-tree";
export const R63_ENDPOINT = "/api/v2/rj_stirling_pdf/closing-binder";
export const R64_ENDPOINT = "/api/v2/rj_stirling_pdf/async-grpc";
export const R65_ENDPOINT = "/api/v2/rj_stirling_pdf/finops-telemetry";

function randomHex(length: number): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.getRandomValues === "function"
  ) {
    const bytes = new Uint8Array(Math.ceil(length / 2));
    crypto.getRandomValues(bytes);
    return Array.from(bytes, (b) => b.toString(16).padStart(2, "0"))
      .join("")
      .slice(0, length);
  }
  let out = "";
  while (out.length < length) {
    out += Math.floor(Math.random() * 16).toString(16);
  }
  return out;
}

export function generateIdempotencyKey(prefix = "b13"): string {
  const ts = Date.now().toString(36);
  return `${prefix}-${ts}-${randomHex(12)}`;
}

export function generateCorrelationId(): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.randomUUID === "function"
  ) {
    return crypto.randomUUID();
  }
  return `corr-${Date.now().toString(36)}-${randomHex(16)}`;
}

function createBatch13Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch13ApiError {
  const err = new Error(message) as Batch13ApiError;
  err.name = "Batch13ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch13ApiError(err: unknown): err is Batch13ApiError {
  return (
    typeof err === "object" &&
    err !== null &&
    "status" in err &&
    "code" in err &&
    "degraded" in err
  );
}

function parseServerMessage(payload: unknown): string | undefined {
  if (!payload || typeof payload !== "object") {
    return typeof payload === "string" && payload.trim()
      ? payload.trim()
      : undefined;
  }
  const obj = payload as Record<string, unknown>;
  for (const key of ["message", "detail", "error", "title"]) {
    const val = obj[key];
    if (typeof val === "string" && val.trim()) {
      return val.trim();
    }
  }
  return undefined;
}

export function extractCollection<T>(payload: unknown): T[] {
  if (Array.isArray(payload)) {
    return payload as T[];
  }
  if (payload && typeof payload === "object") {
    const obj = payload as Record<string, unknown>;
    for (const key of ["items", "data", "content", "records", "results"]) {
      if (Array.isArray(obj[key])) {
        return obj[key] as T[];
      }
    }
  }
  return [];
}

export async function batch13Fetch<T>(
  url: string,
  auth: Batch13AuthConfig,
  options: Batch13FetchOptions = {},
): Promise<Batch13FetchResult<T>> {
  const method = options.method ?? "GET";
  const correlationId = options.correlationId ?? generateCorrelationId();
  const idempotencyKey =
    options.idempotencyKey ?? generateIdempotencyKey(method.toLowerCase());

  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    Accept: "application/json",
    "Idempotency-Key": idempotencyKey,
    "X-Correlation-Id": correlationId,
  };

  if (auth.tenantId.trim()) {
    headers["X-Tenant-Id"] = auth.tenantId.trim();
  }
  if (auth.bearerToken.trim()) {
    headers.Authorization = `Bearer ${auth.bearerToken.trim()}`;
  }
  if (auth.apiKey && auth.apiKey.trim()) {
    headers["X-API-Key"] = auth.apiKey.trim();
  }

  let response: Response;
  try {
    response = await fetch(url, {
      method,
      headers,
      body:
        options.body !== undefined ? JSON.stringify(options.body) : undefined,
      signal: options.signal,
    });
  } catch (networkErr) {
    const message =
      networkErr instanceof Error
        ? `Network error contacting service: ${networkErr.message}`
        : "Network error contacting service.";
    throw createBatch13Error(0, "NETWORK_ERROR", message, correlationId, true);
  }

  const responseCorrelationId =
    response.headers.get("X-Correlation-Id") || correlationId;
  const degradedHeader =
    response.headers.get("X-Degraded")?.toLowerCase() === "true" ||
    response.headers.get("X-Service-Status")?.toLowerCase() === "degraded";

  const rawText = response.status === 204 ? "" : await response.text();
  let parsed: unknown = undefined;
  if (rawText) {
    try {
      parsed = JSON.parse(rawText);
    } catch {
      parsed = rawText;
    }
  }

  if (!response.ok) {
    const serverMsg = parseServerMessage(parsed);
    const retryAfterHeader = response.headers.get("Retry-After");
    const retryAfterSeconds = retryAfterHeader
      ? Number.parseInt(retryAfterHeader, 10)
      : undefined;

    if (response.status === 401) {
      throw createBatch13Error(
        401,
        "UNAUTHORIZED",
        serverMsg ??
          "Unauthorized (401): verify your Bearer token or credentials.",
        responseCorrelationId,
        false,
        undefined,
        parsed,
      );
    }
    if (response.status === 403) {
      throw createBatch13Error(
        403,
        "FORBIDDEN",
        serverMsg ??
          "Forbidden (403): your credentials lack access for this tenant or operation.",
        responseCorrelationId,
        false,
        undefined,
        parsed,
      );
    }
    if (response.status === 409) {
      throw createBatch13Error(
        409,
        "CONFLICT",
        serverMsg ??
          "Conflict (409): version mismatch or duplicate record. Refresh and retry.",
        responseCorrelationId,
        false,
        undefined,
        parsed,
      );
    }
    if (response.status === 429) {
      const waitHint =
        retryAfterSeconds && Number.isFinite(retryAfterSeconds)
          ? ` Retry after ${retryAfterSeconds}s.`
          : "";
      throw createBatch13Error(
        429,
        "RATE_LIMITED",
        serverMsg
          ? `${serverMsg}${waitHint}`
          : `Rate limit exceeded (429). Service is throttled.${waitHint}`,
        responseCorrelationId,
        true,
        Number.isFinite(retryAfterSeconds) ? retryAfterSeconds : undefined,
        parsed,
      );
    }

    const isServerDegraded = response.status >= 500 || degradedHeader;
    throw createBatch13Error(
      response.status,
      `HTTP_${response.status}`,
      serverMsg ?? `Request failed with HTTP ${response.status}.`,
      responseCorrelationId,
      isServerDegraded,
      undefined,
      parsed,
    );
  }

  return {
    data: parsed as T,
    status: response.status,
    correlationId: responseCorrelationId,
    degraded: degradedHeader,
  };
}

export interface Batch13ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch13AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch13FetchResult<TRecord[]>>;
  get: (
    auth: Batch13AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch13FetchResult<TRecord>>;
  create: (
    auth: Batch13AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch13FetchResult<TRecord>>;
  update: (
    auth: Batch13AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch13FetchResult<TRecord>>;
  remove: (
    auth: Batch13AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch13FetchResult<void>>;
  getUsage: (
    auth: Batch13AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch13FetchResult<Batch13UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch13ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch13Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch13Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch13Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch13Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "PATCH",
          body: payload,
          idempotencyKey:
            idempotencyKey ?? generateIdempotencyKey(`${prefix}-patch`),
        },
      );
    },
    remove(auth, id, idempotencyKey) {
      return batch13Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch13Fetch<Batch13UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const webhookPipelineApi = createResourceClient<
  WebhookPipelineRecord,
  WebhookPipelineCreateInput,
  WebhookPipelineUpdateInput
>(R61_ENDPOINT, "r61");

export const wcagTagTreeApi = createResourceClient<
  WcagTagTreeRecord,
  WcagTagTreeCreateInput,
  WcagTagTreeUpdateInput
>(R62_ENDPOINT, "r62");

export const closingBinderApi = createResourceClient<
  ClosingBinderRecord,
  ClosingBinderCreateInput,
  ClosingBinderUpdateInput
>(R63_ENDPOINT, "r63");

export const asyncGrpcApi = createResourceClient<
  AsyncGrpcRecord,
  AsyncGrpcCreateInput,
  AsyncGrpcUpdateInput
>(R64_ENDPOINT, "r64");

export const finOpsTelemetryApi = createResourceClient<
  FinOpsTelemetryRecord,
  FinOpsTelemetryCreateInput,
  FinOpsTelemetryUpdateInput
>(R65_ENDPOINT, "r65");

export function getUiStateBadgeClasses(state: Batch13UiState): string {
  switch (state) {
    case "loading":
      return "bg-blue-100 text-blue-800 border-blue-200";
    case "empty":
      return "bg-slate-100 text-slate-700 border-slate-200";
    case "error":
      return "bg-red-100 text-red-800 border-red-200";
    case "degraded":
      return "bg-amber-100 text-amber-900 border-amber-300";
    case "success":
      return "bg-emerald-100 text-emerald-800 border-emerald-200";
    case "active":
    default:
      return "bg-indigo-100 text-indigo-800 border-indigo-200";
  }
}
