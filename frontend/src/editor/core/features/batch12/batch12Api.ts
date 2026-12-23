export interface Batch12AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch12UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch12ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch12FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch12FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch12UsageMetrics {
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

// R56: R22 ReBAC Workspace & Audit Trail
export interface RebacWorkspaceRecord {
  id: string;
  workspaceName: string;
  relationModel: string;
  principalCount: number;
  auditRetentionDays: number;
  enforceImmutableLog: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface RebacWorkspaceCreateInput {
  workspaceName: string;
  relationModel: string;
  principalCount: number;
  auditRetentionDays: number;
  enforceImmutableLog: boolean;
  status?: string;
}

export interface RebacWorkspaceUpdateInput {
  expectedVersion: number;
  workspaceName?: string;
  relationModel?: string;
  principalCount?: number;
  auditRetentionDays?: number;
  enforceImmutableLog?: boolean;
  status?: string;
}

// R57: Corrupt & Truncated PDF XRef Repair
export interface XrefRepairRecord {
  id: string;
  jobName: string;
  repairStrategy: string;
  maxScanDepth: number;
  recoverOrphanObjects: boolean;
  strictValidation: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface XrefRepairCreateInput {
  jobName: string;
  repairStrategy: string;
  maxScanDepth: number;
  recoverOrphanObjects: boolean;
  strictValidation: boolean;
  status?: string;
}

export interface XrefRepairUpdateInput {
  expectedVersion: number;
  jobName?: string;
  repairStrategy?: string;
  maxScanDepth?: number;
  recoverOrphanObjects?: boolean;
  strictValidation?: boolean;
  status?: string;
}

// R58: Header/Footer, TOC & Auto-Bookmark
export interface TocBookmarkRecord {
  id: string;
  profileName: string;
  headingDetectionMode: string;
  maxDepth: number;
  includePageNumbers: boolean;
  generateHeaderFooter: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface TocBookmarkCreateInput {
  profileName: string;
  headingDetectionMode: string;
  maxDepth: number;
  includePageNumbers: boolean;
  generateHeaderFooter: boolean;
  status?: string;
}

export interface TocBookmarkUpdateInput {
  expectedVersion: number;
  profileName?: string;
  headingDetectionMode?: string;
  maxDepth?: number;
  includePageNumbers?: boolean;
  generateHeaderFooter?: boolean;
  status?: string;
}

// R59: AES-256 Encryption & Policy Unlocker
export interface AesPolicyRecord {
  id: string;
  policyName: string;
  cipherSuite: string;
  keyDerivationRounds: number;
  allowPrinting: boolean;
  allowCopyContent: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface AesPolicyCreateInput {
  policyName: string;
  cipherSuite: string;
  keyDerivationRounds: number;
  allowPrinting: boolean;
  allowCopyContent: boolean;
  status?: string;
}

export interface AesPolicyUpdateInput {
  expectedVersion: number;
  policyName?: string;
  cipherSuite?: string;
  keyDerivationRounds?: number;
  allowPrinting?: boolean;
  allowCopyContent?: boolean;
  status?: string;
}

// R60: MCP Server for Agentic PDF Ops
export interface McpServerRecord {
  id: string;
  serverName: string;
  transportMode: string;
  maxConcurrentTools: number;
  sandboxStrictMode: boolean;
  auditToolCalls: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface McpServerCreateInput {
  serverName: string;
  transportMode: string;
  maxConcurrentTools: number;
  sandboxStrictMode: boolean;
  auditToolCalls: boolean;
  status?: string;
}

export interface McpServerUpdateInput {
  expectedVersion: number;
  serverName?: string;
  transportMode?: string;
  maxConcurrentTools?: number;
  sandboxStrictMode?: boolean;
  auditToolCalls?: boolean;
  status?: string;
}

export const R56_ENDPOINT = "/api/v2/rj_stirling_pdf/rebac-workspace";
export const R57_ENDPOINT = "/api/v2/rj_stirling_pdf/xref-repair";
export const R58_ENDPOINT = "/api/v2/rj_stirling_pdf/toc-bookmark";
export const R59_ENDPOINT = "/api/v2/rj_stirling_pdf/aes-policy";
export const R60_ENDPOINT = "/api/v2/rj_stirling_pdf/mcp-server";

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

export function generateIdempotencyKey(prefix = "b12"): string {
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

function createBatch12Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch12ApiError {
  const err = new Error(message) as Batch12ApiError;
  err.name = "Batch12ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch12ApiError(err: unknown): err is Batch12ApiError {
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

export async function batch12Fetch<T>(
  url: string,
  auth: Batch12AuthConfig,
  options: Batch12FetchOptions = {},
): Promise<Batch12FetchResult<T>> {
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
    throw createBatch12Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch12Error(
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
      throw createBatch12Error(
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
      throw createBatch12Error(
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
      throw createBatch12Error(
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
    throw createBatch12Error(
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

export interface Batch12ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch12AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch12FetchResult<TRecord[]>>;
  get: (
    auth: Batch12AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch12FetchResult<TRecord>>;
  create: (
    auth: Batch12AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch12FetchResult<TRecord>>;
  update: (
    auth: Batch12AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch12FetchResult<TRecord>>;
  remove: (
    auth: Batch12AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch12FetchResult<void>>;
  getUsage: (
    auth: Batch12AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch12FetchResult<Batch12UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch12ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch12Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch12Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch12Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch12Fetch<TRecord>(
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
      return batch12Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch12Fetch<Batch12UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const rebacWorkspaceApi = createResourceClient<
  RebacWorkspaceRecord,
  RebacWorkspaceCreateInput,
  RebacWorkspaceUpdateInput
>(R56_ENDPOINT, "r56");

export const xrefRepairApi = createResourceClient<
  XrefRepairRecord,
  XrefRepairCreateInput,
  XrefRepairUpdateInput
>(R57_ENDPOINT, "r57");

export const tocBookmarkApi = createResourceClient<
  TocBookmarkRecord,
  TocBookmarkCreateInput,
  TocBookmarkUpdateInput
>(R58_ENDPOINT, "r58");

export const aesPolicyApi = createResourceClient<
  AesPolicyRecord,
  AesPolicyCreateInput,
  AesPolicyUpdateInput
>(R59_ENDPOINT, "r59");

export const mcpServerApi = createResourceClient<
  McpServerRecord,
  McpServerCreateInput,
  McpServerUpdateInput
>(R60_ENDPOINT, "r60");

export function getUiStateBadgeClasses(state: Batch12UiState): string {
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
