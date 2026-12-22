export interface Batch16AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch16UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch16ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch16FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch16FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch16UsageMetrics {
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

// R76: Tauri Desktop Studio (Batch + Hotkey)
export interface TauriStudioRecord {
  id: string;
  profileName: string;
  targetPlatform: string;
  globalHotkey: string;
  batchConcurrency: number;
  offlineWatchFolder: boolean;
  hardwareAccelEnabled: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface TauriStudioCreateInput {
  profileName: string;
  targetPlatform: string;
  globalHotkey: string;
  batchConcurrency: number;
  offlineWatchFolder: boolean;
  hardwareAccelEnabled: boolean;
  status?: string;
}

export interface TauriStudioUpdateInput {
  expectedVersion: number;
  profileName?: string;
  targetPlatform?: string;
  globalHotkey?: string;
  batchConcurrency?: number;
  offlineWatchFolder?: boolean;
  hardwareAccelEnabled?: boolean;
  status?: string;
}

// R77: Custom Stamp, QR & Seal Library
export interface StampQrRecord {
  id: string;
  assetName: string;
  assetCategory: string;
  qrErrorCorrection: string;
  dpiResolution: number;
  embedVectorSvg: boolean;
  requireApprovalLock: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface StampQrCreateInput {
  assetName: string;
  assetCategory: string;
  qrErrorCorrection: string;
  dpiResolution: number;
  embedVectorSvg: boolean;
  requireApprovalLock: boolean;
  status?: string;
}

export interface StampQrUpdateInput {
  expectedVersion: number;
  assetName?: string;
  assetCategory?: string;
  qrErrorCorrection?: string;
  dpiResolution?: number;
  embedVectorSvg?: boolean;
  requireApprovalLock?: boolean;
  status?: string;
}

// R78: One-Click Adobe/Foxit Action Migrator
export interface ActionMigRecord {
  id: string;
  migrationName: string;
  sourceVendor: string;
  sequenceFormat: string;
  maxStepsPerAction: number;
  strictParityCheck: boolean;
  generateRollbackBundle: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface ActionMigCreateInput {
  migrationName: string;
  sourceVendor: string;
  sequenceFormat: string;
  maxStepsPerAction: number;
  strictParityCheck: boolean;
  generateRollbackBundle: boolean;
  status?: string;
}

export interface ActionMigUpdateInput {
  expectedVersion: number;
  migrationName?: string;
  sourceVendor?: string;
  sequenceFormat?: string;
  maxStepsPerAction?: number;
  strictParityCheck?: boolean;
  generateRollbackBundle?: boolean;
  status?: string;
}

// R79: Open-Weight AI Model Research
export interface AiWeightsRecord {
  id: string;
  modelName: string;
  licenseClass: string;
  quantizationFormat: string;
  contextWindowK: number;
  localInferenceVerified: boolean;
  allowBenchmarkTelemetry: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface AiWeightsCreateInput {
  modelName: string;
  licenseClass: string;
  quantizationFormat: string;
  contextWindowK: number;
  localInferenceVerified: boolean;
  allowBenchmarkTelemetry: boolean;
  status?: string;
}

export interface AiWeightsUpdateInput {
  expectedVersion: number;
  modelName?: string;
  licenseClass?: string;
  quantizationFormat?: string;
  contextWindowK?: number;
  localInferenceVerified?: boolean;
  allowBenchmarkTelemetry?: boolean;
  status?: string;
}

// R80: Autonomous Natural-Language AI Execution
export interface AutoExecRecord {
  id: string;
  workflowName: string;
  executionMode: string;
  safetyPolicyTier: string;
  maxChainSteps: number;
  requireHumanCheckpoint: boolean;
  emitSignedAuditLog: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface AutoExecCreateInput {
  workflowName: string;
  executionMode: string;
  safetyPolicyTier: string;
  maxChainSteps: number;
  requireHumanCheckpoint: boolean;
  emitSignedAuditLog: boolean;
  status?: string;
}

export interface AutoExecUpdateInput {
  expectedVersion: number;
  workflowName?: string;
  executionMode?: string;
  safetyPolicyTier?: string;
  maxChainSteps?: number;
  requireHumanCheckpoint?: boolean;
  emitSignedAuditLog?: boolean;
  status?: string;
}

export const R76_ENDPOINT = "/api/v2/rj_stirling_pdf/tauri-desktop-studio";
export const R77_ENDPOINT = "/api/v2/rj_stirling_pdf/stamp-qr-library";
export const R78_ENDPOINT = "/api/v2/rj_stirling_pdf/action-migrator";
export const R79_ENDPOINT = "/api/v2/rj_stirling_pdf/ai-model-research";
export const R80_ENDPOINT = "/api/v2/rj_stirling_pdf/auto-nl-execution";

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

export function generateIdempotencyKey(prefix = "b16"): string {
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

function createBatch16Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch16ApiError {
  const err = new Error(message) as Batch16ApiError;
  err.name = "Batch16ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch16ApiError(err: unknown): err is Batch16ApiError {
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

export async function batch16Fetch<T>(
  url: string,
  auth: Batch16AuthConfig,
  options: Batch16FetchOptions = {},
): Promise<Batch16FetchResult<T>> {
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
    throw createBatch16Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch16Error(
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
      throw createBatch16Error(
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
      throw createBatch16Error(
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
      throw createBatch16Error(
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
    throw createBatch16Error(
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

export interface Batch16ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch16AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch16FetchResult<TRecord[]>>;
  get: (
    auth: Batch16AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch16FetchResult<TRecord>>;
  create: (
    auth: Batch16AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch16FetchResult<TRecord>>;
  update: (
    auth: Batch16AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch16FetchResult<TRecord>>;
  remove: (
    auth: Batch16AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch16FetchResult<void>>;
  getUsage: (
    auth: Batch16AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch16FetchResult<Batch16UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch16ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch16Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch16Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch16Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch16Fetch<TRecord>(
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
      return batch16Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch16Fetch<Batch16UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const tauriStudioApi = createResourceClient<
  TauriStudioRecord,
  TauriStudioCreateInput,
  TauriStudioUpdateInput
>(R76_ENDPOINT, "r76");

export const stampQrApi = createResourceClient<
  StampQrRecord,
  StampQrCreateInput,
  StampQrUpdateInput
>(R77_ENDPOINT, "r77");

export const actionMigApi = createResourceClient<
  ActionMigRecord,
  ActionMigCreateInput,
  ActionMigUpdateInput
>(R78_ENDPOINT, "r78");

export const aiWeightsApi = createResourceClient<
  AiWeightsRecord,
  AiWeightsCreateInput,
  AiWeightsUpdateInput
>(R79_ENDPOINT, "r79");

export const autoExecApi = createResourceClient<
  AutoExecRecord,
  AutoExecCreateInput,
  AutoExecUpdateInput
>(R80_ENDPOINT, "r80");

export function getUiStateBadgeClasses(state: Batch16UiState): string {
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
