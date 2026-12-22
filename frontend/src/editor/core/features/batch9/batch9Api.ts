export interface Batch9AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch9UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch9ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch9FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch9FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch9UsageMetrics {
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

// R41: Irreversible Stream+Raster Redact
export interface StreamRasterRedactRecord {
  id: string;
  documentId: string;
  redactionMode: string;
  rasterDpi: number;
  stripMetadata: boolean;
  verifyZeroLeaks: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface StreamRasterRedactCreateInput {
  documentId: string;
  redactionMode: string;
  rasterDpi: number;
  stripMetadata: boolean;
  verifyZeroLeaks: boolean;
  status?: string;
}

export interface StreamRasterRedactUpdateInput {
  expectedVersion: number;
  documentId?: string;
  redactionMode?: string;
  rasterDpi?: number;
  stripMetadata?: boolean;
  verifyZeroLeaks?: boolean;
  status?: string;
}

// R42: Legal Bates Stamping & Slip-Sheets
export interface BatesStampingRecord {
  id: string;
  matterId: string;
  prefix: string;
  startNumber: number;
  zeroPadWidth: number;
  includeSlipSheet: boolean;
  position: string;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface BatesStampingCreateInput {
  matterId: string;
  prefix: string;
  startNumber: number;
  zeroPadWidth: number;
  includeSlipSheet: boolean;
  position: string;
  status?: string;
}

export interface BatesStampingUpdateInput {
  expectedVersion: number;
  matterId?: string;
  prefix?: string;
  startNumber?: number;
  zeroPadWidth?: number;
  includeSlipSheet?: boolean;
  position?: string;
  status?: string;
}

// R43: Browser WASM+OPFS Zero-Upload Mode
export interface WasmOpfsRecord {
  id: string;
  workspaceName: string;
  opfsQuotaMb: number;
  wasmModuleVersion: string;
  offlineEnabled: boolean;
  zeroUploadEnforced: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface WasmOpfsCreateInput {
  workspaceName: string;
  opfsQuotaMb: number;
  wasmModuleVersion: string;
  offlineEnabled: boolean;
  zeroUploadEnforced: boolean;
  status?: string;
}

export interface WasmOpfsUpdateInput {
  expectedVersion: number;
  workspaceName?: string;
  opfsQuotaMb?: number;
  wasmModuleVersion?: string;
  offlineEnabled?: boolean;
  zeroUploadEnforced?: boolean;
  status?: string;
}

// R44: R34 Neural PII-to-Redaction Bridge
export interface PiiBridgeRecord {
  id: string;
  pipelineName: string;
  entityTypes: string[];
  confidenceThreshold: number;
  autoApplyRedaction: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface PiiBridgeCreateInput {
  pipelineName: string;
  entityTypes: string[];
  confidenceThreshold: number;
  autoApplyRedaction: boolean;
  status?: string;
}

export interface PiiBridgeUpdateInput {
  expectedVersion: number;
  pipelineName?: string;
  entityTypes?: string[];
  confidenceThreshold?: number;
  autoApplyRedaction?: boolean;
  status?: string;
}

// R45: VeraPDF-Certified PDF/A-1/2b/3b/4
export interface VeraPdfRecord {
  id: string;
  profileName: string;
  conformanceLevel: string;
  embedIccProfile: boolean;
  autoFixMinorIssues: boolean;
  strictValidation: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface VeraPdfCreateInput {
  profileName: string;
  conformanceLevel: string;
  embedIccProfile: boolean;
  autoFixMinorIssues: boolean;
  strictValidation: boolean;
  status?: string;
}

export interface VeraPdfUpdateInput {
  expectedVersion: number;
  profileName?: string;
  conformanceLevel?: string;
  embedIccProfile?: boolean;
  autoFixMinorIssues?: boolean;
  strictValidation?: boolean;
  status?: string;
}

export const R41_ENDPOINT = "/api/v2/rj_stirling_pdf/stream-raster-redact";
export const R42_ENDPOINT = "/api/v2/rj_stirling_pdf/bates-stamping";
export const R43_ENDPOINT = "/api/v2/rj_stirling_pdf/wasm-opfs";
export const R44_ENDPOINT = "/api/v2/rj_stirling_pdf/pii-redaction-bridge";
export const R45_ENDPOINT = "/api/v2/rj_stirling_pdf/verapdf-pdfa";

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

export function generateIdempotencyKey(prefix = "b9"): string {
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

function createBatch9Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch9ApiError {
  const err = new Error(message) as Batch9ApiError;
  err.name = "Batch9ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch9ApiError(err: unknown): err is Batch9ApiError {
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

export async function batch9Fetch<T>(
  url: string,
  auth: Batch9AuthConfig,
  options: Batch9FetchOptions = {},
): Promise<Batch9FetchResult<T>> {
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
    throw createBatch9Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch9Error(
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
      throw createBatch9Error(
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
      throw createBatch9Error(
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
      throw createBatch9Error(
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
    throw createBatch9Error(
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

export interface Batch9ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch9AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch9FetchResult<TRecord[]>>;
  get: (
    auth: Batch9AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch9FetchResult<TRecord>>;
  create: (
    auth: Batch9AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch9FetchResult<TRecord>>;
  update: (
    auth: Batch9AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch9FetchResult<TRecord>>;
  remove: (
    auth: Batch9AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch9FetchResult<void>>;
  getUsage: (
    auth: Batch9AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch9FetchResult<Batch9UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch9ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch9Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch9Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch9Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch9Fetch<TRecord>(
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
      return batch9Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch9Fetch<Batch9UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const streamRasterRedactApi = createResourceClient<
  StreamRasterRedactRecord,
  StreamRasterRedactCreateInput,
  StreamRasterRedactUpdateInput
>(R41_ENDPOINT, "r41");

export const batesStampingApi = createResourceClient<
  BatesStampingRecord,
  BatesStampingCreateInput,
  BatesStampingUpdateInput
>(R42_ENDPOINT, "r42");

export const wasmOpfsApi = createResourceClient<
  WasmOpfsRecord,
  WasmOpfsCreateInput,
  WasmOpfsUpdateInput
>(R43_ENDPOINT, "r43");

export const piiBridgeApi = createResourceClient<
  PiiBridgeRecord,
  PiiBridgeCreateInput,
  PiiBridgeUpdateInput
>(R44_ENDPOINT, "r44");

export const veraPdfApi = createResourceClient<
  VeraPdfRecord,
  VeraPdfCreateInput,
  VeraPdfUpdateInput
>(R45_ENDPOINT, "r45");

export function getUiStateBadgeClasses(state: Batch9UiState): string {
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
