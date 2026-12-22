export interface Batch14AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch14UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch14ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch14FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch14FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch14UsageMetrics {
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

// R66: Multi-Page Blank, Skew & Dupe Cleaner
export interface PageCleanRecord {
  id: string;
  profileName: string;
  cleanupMode: string;
  blankThresholdPercent: number;
  deskewMaxDegrees: number;
  removeDuplicatePages: boolean;
  preserveBookmarks: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface PageCleanCreateInput {
  profileName: string;
  cleanupMode: string;
  blankThresholdPercent: number;
  deskewMaxDegrees: number;
  removeDuplicatePages: boolean;
  preserveBookmarks: boolean;
  status?: string;
}

export interface PageCleanUpdateInput {
  expectedVersion: number;
  profileName?: string;
  cleanupMode?: string;
  blankThresholdPercent?: number;
  deskewMaxDegrees?: number;
  removeDuplicatePages?: boolean;
  preserveBookmarks?: boolean;
  status?: string;
}

// R67: Portfolio Attachment & Email EML Pack
export interface EmlPackRecord {
  id: string;
  packName: string;
  sourceFormat: string;
  maxAttachments: number;
  includeHeadersCover: boolean;
  embedOriginalEml: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface EmlPackCreateInput {
  packName: string;
  sourceFormat: string;
  maxAttachments: number;
  includeHeadersCover: boolean;
  embedOriginalEml: boolean;
  status?: string;
}

export interface EmlPackUpdateInput {
  expectedVersion: number;
  packName?: string;
  sourceFormat?: string;
  maxAttachments?: number;
  includeHeadersCover?: boolean;
  embedOriginalEml?: boolean;
  status?: string;
}

// R68: Font Subset, Embed & Outline Flattener
export interface FontFlatRecord {
  id: string;
  policyName: string;
  fontStrategy: string;
  targetPdfStandard: string;
  subsetMinGlyphs: number;
  embedBase14Fonts: boolean;
  convertToOutlines: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface FontFlatCreateInput {
  policyName: string;
  fontStrategy: string;
  targetPdfStandard: string;
  subsetMinGlyphs: number;
  embedBase14Fonts: boolean;
  convertToOutlines: boolean;
  status?: string;
}

export interface FontFlatUpdateInput {
  expectedVersion: number;
  policyName?: string;
  fontStrategy?: string;
  targetPdfStandard?: string;
  subsetMinGlyphs?: number;
  embedBase14Fonts?: boolean;
  convertToOutlines?: boolean;
  status?: string;
}

// R69: Vector-to-CAD / Layer (OCG) Manager
export interface OcgCadRecord {
  id: string;
  layerSetName: string;
  cadExportFormat: string;
  layerCount: number;
  flattenHiddenLayers: boolean;
  preserveVectorScale: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface OcgCadCreateInput {
  layerSetName: string;
  cadExportFormat: string;
  layerCount: number;
  flattenHiddenLayers: boolean;
  preserveVectorScale: boolean;
  status?: string;
}

export interface OcgCadUpdateInput {
  expectedVersion: number;
  layerSetName?: string;
  cadExportFormat?: string;
  layerCount?: number;
  flattenHiddenLayers?: boolean;
  preserveVectorScale?: boolean;
  status?: string;
}

// R70: RAM-Only Zero-Disk Ephemeral Mode
export interface RamOnlyRecord {
  id: string;
  sessionPolicyName: string;
  memoryGuardMode: string;
  maxMemoryMb: number;
  zeroizeOnComplete: boolean;
  blockTempDiskSpill: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface RamOnlyCreateInput {
  sessionPolicyName: string;
  memoryGuardMode: string;
  maxMemoryMb: number;
  zeroizeOnComplete: boolean;
  blockTempDiskSpill: boolean;
  status?: string;
}

export interface RamOnlyUpdateInput {
  expectedVersion: number;
  sessionPolicyName?: string;
  memoryGuardMode?: string;
  maxMemoryMb?: number;
  zeroizeOnComplete?: boolean;
  blockTempDiskSpill?: boolean;
  status?: string;
}

export const R66_ENDPOINT = "/api/v2/rj_stirling_pdf/page-cleaner";
export const R67_ENDPOINT = "/api/v2/rj_stirling_pdf/eml-pack";
export const R68_ENDPOINT = "/api/v2/rj_stirling_pdf/font-flattener";
export const R69_ENDPOINT = "/api/v2/rj_stirling_pdf/ocg-cad-layer";
export const R70_ENDPOINT = "/api/v2/rj_stirling_pdf/ram-ephemeral";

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

export function generateIdempotencyKey(prefix = "b14"): string {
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

function createBatch14Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch14ApiError {
  const err = new Error(message) as Batch14ApiError;
  err.name = "Batch14ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch14ApiError(err: unknown): err is Batch14ApiError {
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

export async function batch14Fetch<T>(
  url: string,
  auth: Batch14AuthConfig,
  options: Batch14FetchOptions = {},
): Promise<Batch14FetchResult<T>> {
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
    throw createBatch14Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch14Error(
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
      throw createBatch14Error(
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
      throw createBatch14Error(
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
      throw createBatch14Error(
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
    throw createBatch14Error(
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

export interface Batch14ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch14AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch14FetchResult<TRecord[]>>;
  get: (
    auth: Batch14AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch14FetchResult<TRecord>>;
  create: (
    auth: Batch14AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch14FetchResult<TRecord>>;
  update: (
    auth: Batch14AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch14FetchResult<TRecord>>;
  remove: (
    auth: Batch14AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch14FetchResult<void>>;
  getUsage: (
    auth: Batch14AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch14FetchResult<Batch14UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch14ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch14Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch14Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch14Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch14Fetch<TRecord>(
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
      return batch14Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch14Fetch<Batch14UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const pageCleanApi = createResourceClient<
  PageCleanRecord,
  PageCleanCreateInput,
  PageCleanUpdateInput
>(R66_ENDPOINT, "r66");

export const emlPackApi = createResourceClient<
  EmlPackRecord,
  EmlPackCreateInput,
  EmlPackUpdateInput
>(R67_ENDPOINT, "r67");

export const fontFlatApi = createResourceClient<
  FontFlatRecord,
  FontFlatCreateInput,
  FontFlatUpdateInput
>(R68_ENDPOINT, "r68");

export const ocgCadApi = createResourceClient<
  OcgCadRecord,
  OcgCadCreateInput,
  OcgCadUpdateInput
>(R69_ENDPOINT, "r69");

export const ramOnlyApi = createResourceClient<
  RamOnlyRecord,
  RamOnlyCreateInput,
  RamOnlyUpdateInput
>(R70_ENDPOINT, "r70");

export function getUiStateBadgeClasses(state: Batch14UiState): string {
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
