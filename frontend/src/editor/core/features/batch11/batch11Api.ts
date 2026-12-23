export interface Batch11AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch11UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch11ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch11FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch11FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch11UsageMetrics {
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

// R51: Pixel + Structural PDF Diff Comparator
export interface PdfDiffRecord {
  id: string;
  jobName: string;
  diffMode: string;
  renderDpi: number;
  pixelThreshold: number;
  ignoreAnnotations: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface PdfDiffCreateInput {
  jobName: string;
  diffMode: string;
  renderDpi: number;
  pixelThreshold: number;
  ignoreAnnotations: boolean;
  status?: string;
}

export interface PdfDiffUpdateInput {
  expectedVersion: number;
  jobName?: string;
  diffMode?: string;
  renderDpi?: number;
  pixelThreshold?: number;
  ignoreAnnotations?: boolean;
  status?: string;
}

// R52: Watched-Folder & S3/R2 Batch Daemon
export interface WatchDaemonRecord {
  id: string;
  watchName: string;
  sourceType: string;
  sourceUri: string;
  pollIntervalSeconds: number;
  maxConcurrency: number;
  deleteAfterProcess: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface WatchDaemonCreateInput {
  watchName: string;
  sourceType: string;
  sourceUri: string;
  pollIntervalSeconds: number;
  maxConcurrency: number;
  deleteAfterProcess: boolean;
  status?: string;
}

export interface WatchDaemonUpdateInput {
  expectedVersion: number;
  watchName?: string;
  sourceType?: string;
  sourceUri?: string;
  pollIntervalSeconds?: number;
  maxConcurrency?: number;
  deleteAfterProcess?: boolean;
  status?: string;
}

// R53: Metadata, XMP, JS & Embedded-File Scrub
export interface MetaScrubRecord {
  id: string;
  profileName: string;
  scrubMode: string;
  stripXmp: boolean;
  stripJavascript: boolean;
  stripEmbeddedFiles: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface MetaScrubCreateInput {
  profileName: string;
  scrubMode: string;
  stripXmp: boolean;
  stripJavascript: boolean;
  stripEmbeddedFiles: boolean;
  status?: string;
}

export interface MetaScrubUpdateInput {
  expectedVersion: number;
  profileName?: string;
  scrubMode?: string;
  stripXmp?: boolean;
  stripJavascript?: boolean;
  stripEmbeddedFiles?: boolean;
  status?: string;
}

// R54: Booklet, N-Up, Crop & Print Preflight
export interface PreflightRecord {
  id: string;
  presetName: string;
  impositionLayout: string;
  targetColorSpace: string;
  bleedMm: number;
  autoCropMarks: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface PreflightCreateInput {
  presetName: string;
  impositionLayout: string;
  targetColorSpace: string;
  bleedMm: number;
  autoCropMarks: boolean;
  status?: string;
}

export interface PreflightUpdateInput {
  expectedVersion: number;
  presetName?: string;
  impositionLayout?: string;
  targetColorSpace?: string;
  bleedMm?: number;
  autoCropMarks?: boolean;
  status?: string;
}

// R55: Interactive AcroForm Builder & Flatten
export interface AcroFormRecord {
  id: string;
  formName: string;
  fieldSchemaMode: string;
  fieldCount: number;
  flattenOnExport: boolean;
  needAppearances: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface AcroFormCreateInput {
  formName: string;
  fieldSchemaMode: string;
  fieldCount: number;
  flattenOnExport: boolean;
  needAppearances: boolean;
  status?: string;
}

export interface AcroFormUpdateInput {
  expectedVersion: number;
  formName?: string;
  fieldSchemaMode?: string;
  fieldCount?: number;
  flattenOnExport?: boolean;
  needAppearances?: boolean;
  status?: string;
}

export const R51_ENDPOINT = "/api/v2/rj_stirling_pdf/pdf-diff";
export const R52_ENDPOINT = "/api/v2/rj_stirling_pdf/watch-daemon";
export const R53_ENDPOINT = "/api/v2/rj_stirling_pdf/metadata-scrub";
export const R54_ENDPOINT = "/api/v2/rj_stirling_pdf/print-preflight";
export const R55_ENDPOINT = "/api/v2/rj_stirling_pdf/acroform-builder";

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

export function generateIdempotencyKey(prefix = "b11"): string {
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

function createBatch11Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch11ApiError {
  const err = new Error(message) as Batch11ApiError;
  err.name = "Batch11ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch11ApiError(err: unknown): err is Batch11ApiError {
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

export async function batch11Fetch<T>(
  url: string,
  auth: Batch11AuthConfig,
  options: Batch11FetchOptions = {},
): Promise<Batch11FetchResult<T>> {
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
    throw createBatch11Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch11Error(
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
      throw createBatch11Error(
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
      throw createBatch11Error(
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
      throw createBatch11Error(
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
    throw createBatch11Error(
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

export interface Batch11ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch11AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch11FetchResult<TRecord[]>>;
  get: (
    auth: Batch11AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch11FetchResult<TRecord>>;
  create: (
    auth: Batch11AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch11FetchResult<TRecord>>;
  update: (
    auth: Batch11AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch11FetchResult<TRecord>>;
  remove: (
    auth: Batch11AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch11FetchResult<void>>;
  getUsage: (
    auth: Batch11AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch11FetchResult<Batch11UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch11ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch11Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch11Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch11Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch11Fetch<TRecord>(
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
      return batch11Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch11Fetch<Batch11UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const pdfDiffApi = createResourceClient<
  PdfDiffRecord,
  PdfDiffCreateInput,
  PdfDiffUpdateInput
>(R51_ENDPOINT, "r51");

export const watchDaemonApi = createResourceClient<
  WatchDaemonRecord,
  WatchDaemonCreateInput,
  WatchDaemonUpdateInput
>(R52_ENDPOINT, "r52");

export const metaScrubApi = createResourceClient<
  MetaScrubRecord,
  MetaScrubCreateInput,
  MetaScrubUpdateInput
>(R53_ENDPOINT, "r53");

export const preflightApi = createResourceClient<
  PreflightRecord,
  PreflightCreateInput,
  PreflightUpdateInput
>(R54_ENDPOINT, "r54");

export const acroFormApi = createResourceClient<
  AcroFormRecord,
  AcroFormCreateInput,
  AcroFormUpdateInput
>(R55_ENDPOINT, "r55");

export function getUiStateBadgeClasses(state: Batch11UiState): string {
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
