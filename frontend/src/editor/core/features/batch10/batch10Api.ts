export interface Batch10AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch10UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch10ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch10FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch10FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch10UsageMetrics {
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

// R46: R35 Dynamic VDR Watermark & Stego
export interface VdrStegoRecord {
  id: string;
  roomId: string;
  watermarkTemplate: string;
  stegoMode: string;
  opacityPercent: number;
  forensicHashEnabled: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface VdrStegoCreateInput {
  roomId: string;
  watermarkTemplate: string;
  stegoMode: string;
  opacityPercent: number;
  forensicHashEnabled: boolean;
  status?: string;
}

export interface VdrStegoUpdateInput {
  expectedVersion: number;
  roomId?: string;
  watermarkTemplate?: string;
  stegoMode?: string;
  opacityPercent?: number;
  forensicHashEnabled?: boolean;
  status?: string;
}

// R47: R33 Pre-Sign AcroForm & LTV Prep
export interface LtvPrepRecord {
  id: string;
  profileName: string;
  embedOcsp: boolean;
  embedCrl: boolean;
  lockAcroFormFields: boolean;
  signatureStandard: string;
  tsaUrl: string;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface LtvPrepCreateInput {
  profileName: string;
  embedOcsp: boolean;
  embedCrl: boolean;
  lockAcroFormFields: boolean;
  signatureStandard: string;
  tsaUrl: string;
  status?: string;
}

export interface LtvPrepUpdateInput {
  expectedVersion: number;
  profileName?: string;
  embedOcsp?: boolean;
  embedCrl?: boolean;
  lockAcroFormFields?: boolean;
  signatureStandard?: string;
  tsaUrl?: string;
  status?: string;
}

// R48: Visual PDF Pipeline DAG Builder
export interface PipelineDagRecord {
  id: string;
  dagName: string;
  nodesCount: number;
  parallelismLimit: number;
  retryPolicy: string;
  validateAcyclic: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface PipelineDagCreateInput {
  dagName: string;
  nodesCount: number;
  parallelismLimit: number;
  retryPolicy: string;
  validateAcyclic: boolean;
  status?: string;
}

export interface PipelineDagUpdateInput {
  expectedVersion: number;
  dagName?: string;
  nodesCount?: number;
  parallelismLimit?: number;
  retryPolicy?: string;
  validateAcyclic?: boolean;
  status?: string;
}

// R49: R01/R34 Intake & Split-Boundary Gate
export interface IntakeGateRecord {
  id: string;
  gateName: string;
  splitStrategy: string;
  confidenceThreshold: number;
  quarantineOnFailure: boolean;
  ocrPreflightEnabled: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface IntakeGateCreateInput {
  gateName: string;
  splitStrategy: string;
  confidenceThreshold: number;
  quarantineOnFailure: boolean;
  ocrPreflightEnabled: boolean;
  status?: string;
}

export interface IntakeGateUpdateInput {
  expectedVersion: number;
  gateName?: string;
  splitStrategy?: string;
  confidenceThreshold?: number;
  quarantineOnFailure?: boolean;
  ocrPreflightEnabled?: boolean;
  status?: string;
}

// R50: Deep Compression MRC + JBIG2/JPEG2K
export interface DeepCompressionRecord {
  id: string;
  presetName: string;
  compressionCodec: string;
  targetDpi: number;
  mrcLayerSplit: boolean;
  losslessMask: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface DeepCompressionCreateInput {
  presetName: string;
  compressionCodec: string;
  targetDpi: number;
  mrcLayerSplit: boolean;
  losslessMask: boolean;
  status?: string;
}

export interface DeepCompressionUpdateInput {
  expectedVersion: number;
  presetName?: string;
  compressionCodec?: string;
  targetDpi?: number;
  mrcLayerSplit?: boolean;
  losslessMask?: boolean;
  status?: string;
}

export const R46_ENDPOINT = "/api/v2/rj_stirling_pdf/vdr-watermark-stego";
export const R47_ENDPOINT = "/api/v2/rj_stirling_pdf/ltv-prep";
export const R48_ENDPOINT = "/api/v2/rj_stirling_pdf/pipeline-dag";
export const R49_ENDPOINT = "/api/v2/rj_stirling_pdf/intake-split-gate";
export const R50_ENDPOINT = "/api/v2/rj_stirling_pdf/deep-compression";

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

export function generateIdempotencyKey(prefix = "b10"): string {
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

function createBatch10Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch10ApiError {
  const err = new Error(message) as Batch10ApiError;
  err.name = "Batch10ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch10ApiError(err: unknown): err is Batch10ApiError {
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

export async function batch10Fetch<T>(
  url: string,
  auth: Batch10AuthConfig,
  options: Batch10FetchOptions = {},
): Promise<Batch10FetchResult<T>> {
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
    throw createBatch10Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch10Error(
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
      throw createBatch10Error(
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
      throw createBatch10Error(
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
      throw createBatch10Error(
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
    throw createBatch10Error(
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

export interface Batch10ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch10AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch10FetchResult<TRecord[]>>;
  get: (
    auth: Batch10AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch10FetchResult<TRecord>>;
  create: (
    auth: Batch10AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch10FetchResult<TRecord>>;
  update: (
    auth: Batch10AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch10FetchResult<TRecord>>;
  remove: (
    auth: Batch10AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch10FetchResult<void>>;
  getUsage: (
    auth: Batch10AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch10FetchResult<Batch10UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch10ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch10Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch10Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch10Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch10Fetch<TRecord>(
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
      return batch10Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch10Fetch<Batch10UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const vdrStegoApi = createResourceClient<
  VdrStegoRecord,
  VdrStegoCreateInput,
  VdrStegoUpdateInput
>(R46_ENDPOINT, "r46");

export const ltvPrepApi = createResourceClient<
  LtvPrepRecord,
  LtvPrepCreateInput,
  LtvPrepUpdateInput
>(R47_ENDPOINT, "r47");

export const pipelineDagApi = createResourceClient<
  PipelineDagRecord,
  PipelineDagCreateInput,
  PipelineDagUpdateInput
>(R48_ENDPOINT, "r48");

export const intakeGateApi = createResourceClient<
  IntakeGateRecord,
  IntakeGateCreateInput,
  IntakeGateUpdateInput
>(R49_ENDPOINT, "r49");

export const deepCompressionApi = createResourceClient<
  DeepCompressionRecord,
  DeepCompressionCreateInput,
  DeepCompressionUpdateInput
>(R50_ENDPOINT, "r50");

export function getUiStateBadgeClasses(state: Batch10UiState): string {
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
