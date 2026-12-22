export interface Batch8AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch8UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch8ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch8FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch8FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch8UsageMetrics {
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

// R36: Active-Active Multi-Region Geo-Replication
export interface GeoReplicationRecord {
  id: string;
  primaryRegion: string;
  replicaRegions: string[];
  conflictResolution: string;
  rpoSeconds: number;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface GeoReplicationCreateInput {
  primaryRegion: string;
  replicaRegions: string[];
  conflictResolution: string;
  rpoSeconds: number;
  status?: string;
}

export interface GeoReplicationUpdateInput {
  expectedVersion: number;
  primaryRegion?: string;
  replicaRegions?: string[];
  conflictResolution?: string;
  rpoSeconds?: number;
  status?: string;
}

// R37: Cross-Org Federated Sharing & Data Marketplace
export interface FederationRecord {
  id: string;
  targetOrgId: string;
  datasetSlug: string;
  accessScope: string;
  revenueShareBps: number;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface FederationCreateInput {
  targetOrgId: string;
  datasetSlug: string;
  accessScope: string;
  revenueShareBps: number;
  status?: string;
}

export interface FederationUpdateInput {
  expectedVersion: number;
  targetOrgId?: string;
  datasetSlug?: string;
  accessScope?: string;
  revenueShareBps?: number;
  status?: string;
}

// R38: Standalone Web Application
export interface WebAppRecord {
  id: string;
  appSlug: string;
  customOrigin: string;
  bundleVersion: string;
  themeMode: string;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface WebAppCreateInput {
  appSlug: string;
  customOrigin: string;
  bundleVersion: string;
  themeMode: string;
  status?: string;
}

export interface WebAppUpdateInput {
  expectedVersion: number;
  appSlug?: string;
  customOrigin?: string;
  bundleVersion?: string;
  themeMode?: string;
  status?: string;
}

// R39: Standalone Desktop Application
export interface DesktopAppRecord {
  id: string;
  platformTarget: string;
  releaseChannel: string;
  semver: string;
  minOsVersion: string;
  artifactUrl: string;
  artifactSha256: string;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface DesktopAppCreateInput {
  platformTarget: string;
  releaseChannel: string;
  semver: string;
  minOsVersion: string;
  artifactUrl: string;
  artifactSha256: string;
  status?: string;
}

export interface DesktopAppUpdateInput {
  expectedVersion: number;
  platformTarget?: string;
  releaseChannel?: string;
  semver?: string;
  minOsVersion?: string;
  artifactUrl?: string;
  artifactSha256?: string;
  status?: string;
}

// R40: Final Platform Integration
export interface PlatformIntegrationRecord {
  id: string;
  manifestName: string;
  rolloutStage: string;
  healthQuorumPct: number;
  moduleEdges: string[];
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface PlatformIntegrationCreateInput {
  manifestName: string;
  rolloutStage: string;
  healthQuorumPct: number;
  moduleEdges: string[];
  status?: string;
}

export interface PlatformIntegrationUpdateInput {
  expectedVersion: number;
  manifestName?: string;
  rolloutStage?: string;
  healthQuorumPct?: number;
  moduleEdges?: string[];
  status?: string;
}

export const R36_ENDPOINT = "/api/v2/rj_stirling_pdf/geo-replication";
export const R37_ENDPOINT = "/api/v2/rj_stirling_pdf/federated-sharing";
export const R38_ENDPOINT = "/api/v2/rj_stirling_pdf/web-app";
export const R39_ENDPOINT = "/api/v2/rj_stirling_pdf/desktop-app";
export const R40_ENDPOINT = "/api/v2/rj_stirling_pdf/platform-integration";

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

export function generateIdempotencyKey(prefix = "b8"): string {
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

function createBatch8Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch8ApiError {
  const err = new Error(message) as Batch8ApiError;
  err.name = "Batch8ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch8ApiError(err: unknown): err is Batch8ApiError {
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

export async function batch8Fetch<T>(
  url: string,
  auth: Batch8AuthConfig,
  options: Batch8FetchOptions = {},
): Promise<Batch8FetchResult<T>> {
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
    throw createBatch8Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch8Error(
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
      throw createBatch8Error(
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
      throw createBatch8Error(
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
      throw createBatch8Error(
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
    throw createBatch8Error(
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

export interface Batch8ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch8AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch8FetchResult<TRecord[]>>;
  get: (
    auth: Batch8AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch8FetchResult<TRecord>>;
  create: (
    auth: Batch8AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch8FetchResult<TRecord>>;
  update: (
    auth: Batch8AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch8FetchResult<TRecord>>;
  remove: (
    auth: Batch8AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch8FetchResult<void>>;
  getUsage: (
    auth: Batch8AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch8FetchResult<Batch8UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch8ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch8Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch8Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch8Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch8Fetch<TRecord>(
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
      return batch8Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch8Fetch<Batch8UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const geoReplicationApi = createResourceClient<
  GeoReplicationRecord,
  GeoReplicationCreateInput,
  GeoReplicationUpdateInput
>(R36_ENDPOINT, "r36");

export const federatedSharingApi = createResourceClient<
  FederationRecord,
  FederationCreateInput,
  FederationUpdateInput
>(R37_ENDPOINT, "r37");

export const webAppApi = createResourceClient<
  WebAppRecord,
  WebAppCreateInput,
  WebAppUpdateInput
>(R38_ENDPOINT, "r38");

export const desktopAppApi = createResourceClient<
  DesktopAppRecord,
  DesktopAppCreateInput,
  DesktopAppUpdateInput
>(R39_ENDPOINT, "r39");

export const platformIntegrationApi = createResourceClient<
  PlatformIntegrationRecord,
  PlatformIntegrationCreateInput,
  PlatformIntegrationUpdateInput
>(R40_ENDPOINT, "r40");

export function getUiStateBadgeClasses(state: Batch8UiState): string {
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
