export interface Batch15AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey?: string;
}

export type Batch15UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch15ApiError extends Error {
  status: number;
  code: string;
  correlationId: string;
  retryAfterSeconds?: number;
  degraded: boolean;
  details?: unknown;
}

export interface Batch15FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch15FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export interface Batch15UsageMetrics {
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

// R71: R30/R05 Slide & Web-Asset PDF Importer
export interface SlideWebRecord {
  id: string;
  importerName: string;
  sourceAssetType: string;
  pageLayoutMode: string;
  maxRenderDpi: number;
  embedWebFonts: boolean;
  stripTrackerScripts: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface SlideWebCreateInput {
  importerName: string;
  sourceAssetType: string;
  pageLayoutMode: string;
  maxRenderDpi: number;
  embedWebFonts: boolean;
  stripTrackerScripts: boolean;
  status?: string;
}

export interface SlideWebUpdateInput {
  expectedVersion: number;
  importerName?: string;
  sourceAssetType?: string;
  pageLayoutMode?: string;
  maxRenderDpi?: number;
  embedWebFonts?: boolean;
  stripTrackerScripts?: boolean;
  status?: string;
}

// R72: Automated Invoice/Check Burst Splitter
export interface BurstSplitRecord {
  id: string;
  ruleName: string;
  splitStrategy: string;
  delimiterPattern: string;
  maxPagesPerBurst: number;
  extractMetadataJson: boolean;
  preserveMicrFont: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface BurstSplitCreateInput {
  ruleName: string;
  splitStrategy: string;
  delimiterPattern: string;
  maxPagesPerBurst: number;
  extractMetadataJson: boolean;
  preserveMicrFont: boolean;
  status?: string;
}

export interface BurstSplitUpdateInput {
  expectedVersion: number;
  ruleName?: string;
  splitStrategy?: string;
  delimiterPattern?: string;
  maxPagesPerBurst?: number;
  extractMetadataJson?: boolean;
  preserveMicrFont?: boolean;
  status?: string;
}

// R73: Sovereign Air-Gapped K8s Helm Suite
export interface AirgapK8sRecord {
  id: string;
  releaseName: string;
  helmChartChannel: string;
  replicaCount: number;
  fipsModeEnabled: boolean;
  offlineRegistryMirrored: boolean;
  enforceNetworkPolicy: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface AirgapK8sCreateInput {
  releaseName: string;
  helmChartChannel: string;
  replicaCount: number;
  fipsModeEnabled: boolean;
  offlineRegistryMirrored: boolean;
  enforceNetworkPolicy: boolean;
  status?: string;
}

export interface AirgapK8sUpdateInput {
  expectedVersion: number;
  releaseName?: string;
  helmChartChannel?: string;
  replicaCount?: number;
  fipsModeEnabled?: boolean;
  offlineRegistryMirrored?: boolean;
  enforceNetworkPolicy?: boolean;
  status?: string;
}

// R74: Chrome/Edge Extension Quick-PDF Dock
export interface ExtDockRecord {
  id: string;
  dockProfileName: string;
  browserTarget: string;
  hotkeyBinding: string;
  maxQuickActions: number;
  captureSelectionOnly: boolean;
  syncEnterprisePolicy: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface ExtDockCreateInput {
  dockProfileName: string;
  browserTarget: string;
  hotkeyBinding: string;
  maxQuickActions: number;
  captureSelectionOnly: boolean;
  syncEnterprisePolicy: boolean;
  status?: string;
}

export interface ExtDockUpdateInput {
  expectedVersion: number;
  dockProfileName?: string;
  browserTarget?: string;
  hotkeyBinding?: string;
  maxQuickActions?: number;
  captureSelectionOnly?: boolean;
  syncEnterprisePolicy?: boolean;
  status?: string;
}

// R75: R08 E2EE Encrypted Batch Archive
export interface E2eeZipRecord {
  id: string;
  archivePolicyName: string;
  cipherSuite: string;
  kdfIterations: number;
  retentionDays: number;
  zeroKnowledgeKeyWrap: boolean;
  includeAuditManifest: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface E2eeZipCreateInput {
  archivePolicyName: string;
  cipherSuite: string;
  kdfIterations: number;
  retentionDays: number;
  zeroKnowledgeKeyWrap: boolean;
  includeAuditManifest: boolean;
  status?: string;
}

export interface E2eeZipUpdateInput {
  expectedVersion: number;
  archivePolicyName?: string;
  cipherSuite?: string;
  kdfIterations?: number;
  retentionDays?: number;
  zeroKnowledgeKeyWrap?: boolean;
  includeAuditManifest?: boolean;
  status?: string;
}

export const R71_ENDPOINT = "/api/v2/rj_stirling_pdf/slide-web-importer";
export const R72_ENDPOINT = "/api/v2/rj_stirling_pdf/burst-splitter";
export const R73_ENDPOINT = "/api/v2/rj_stirling_pdf/airgap-k8s-helm";
export const R74_ENDPOINT = "/api/v2/rj_stirling_pdf/extension-quick-dock";
export const R75_ENDPOINT = "/api/v2/rj_stirling_pdf/e2ee-batch-archive";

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

export function generateIdempotencyKey(prefix = "b15"): string {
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

function createBatch15Error(
  status: number,
  code: string,
  message: string,
  correlationId: string,
  degraded: boolean,
  retryAfterSeconds?: number,
  details?: unknown,
): Batch15ApiError {
  const err = new Error(message) as Batch15ApiError;
  err.name = "Batch15ApiError";
  err.status = status;
  err.code = code;
  err.correlationId = correlationId;
  err.degraded = degraded;
  err.retryAfterSeconds = retryAfterSeconds;
  err.details = details;
  return err;
}

export function isBatch15ApiError(err: unknown): err is Batch15ApiError {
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

export async function batch15Fetch<T>(
  url: string,
  auth: Batch15AuthConfig,
  options: Batch15FetchOptions = {},
): Promise<Batch15FetchResult<T>> {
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
    throw createBatch15Error(0, "NETWORK_ERROR", message, correlationId, true);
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
      throw createBatch15Error(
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
      throw createBatch15Error(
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
      throw createBatch15Error(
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
      throw createBatch15Error(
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
    throw createBatch15Error(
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

export interface Batch15ResourceClient<TRecord, TCreate, TUpdate> {
  endpoint: string;
  list: (
    auth: Batch15AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch15FetchResult<TRecord[]>>;
  get: (
    auth: Batch15AuthConfig,
    id: string,
    signal?: AbortSignal,
  ) => Promise<Batch15FetchResult<TRecord>>;
  create: (
    auth: Batch15AuthConfig,
    payload: TCreate,
    idempotencyKey?: string,
  ) => Promise<Batch15FetchResult<TRecord>>;
  update: (
    auth: Batch15AuthConfig,
    id: string,
    payload: TUpdate,
    idempotencyKey?: string,
  ) => Promise<Batch15FetchResult<TRecord>>;
  remove: (
    auth: Batch15AuthConfig,
    id: string,
    idempotencyKey?: string,
  ) => Promise<Batch15FetchResult<void>>;
  getUsage: (
    auth: Batch15AuthConfig,
    signal?: AbortSignal,
  ) => Promise<Batch15FetchResult<Batch15UsageMetrics>>;
}

function createResourceClient<TRecord, TCreate, TUpdate>(
  endpoint: string,
  prefix: string,
): Batch15ResourceClient<TRecord, TCreate, TUpdate> {
  return {
    endpoint,
    async list(auth, signal) {
      const res = await batch15Fetch<unknown>(endpoint, auth, {
        method: "GET",
        signal,
      });
      return {
        ...res,
        data: extractCollection<TRecord>(res.data),
      };
    },
    get(auth, id, signal) {
      return batch15Fetch<TRecord>(
        `${endpoint}/${encodeURIComponent(id)}`,
        auth,
        {
          method: "GET",
          signal,
        },
      );
    },
    create(auth, payload, idempotencyKey) {
      return batch15Fetch<TRecord>(endpoint, auth, {
        method: "POST",
        body: payload,
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-create`),
      });
    },
    update(auth, id, payload, idempotencyKey) {
      return batch15Fetch<TRecord>(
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
      return batch15Fetch<void>(`${endpoint}/${encodeURIComponent(id)}`, auth, {
        method: "DELETE",
        idempotencyKey:
          idempotencyKey ?? generateIdempotencyKey(`${prefix}-del`),
      });
    },
    getUsage(auth, signal) {
      return batch15Fetch<Batch15UsageMetrics>(`${endpoint}/usage`, auth, {
        method: "GET",
        signal,
      });
    },
  };
}

export const slideWebApi = createResourceClient<
  SlideWebRecord,
  SlideWebCreateInput,
  SlideWebUpdateInput
>(R71_ENDPOINT, "r71");

export const burstSplitApi = createResourceClient<
  BurstSplitRecord,
  BurstSplitCreateInput,
  BurstSplitUpdateInput
>(R72_ENDPOINT, "r72");

export const airgapK8sApi = createResourceClient<
  AirgapK8sRecord,
  AirgapK8sCreateInput,
  AirgapK8sUpdateInput
>(R73_ENDPOINT, "r73");

export const extDockApi = createResourceClient<
  ExtDockRecord,
  ExtDockCreateInput,
  ExtDockUpdateInput
>(R74_ENDPOINT, "r74");

export const e2eeZipApi = createResourceClient<
  E2eeZipRecord,
  E2eeZipCreateInput,
  E2eeZipUpdateInput
>(R75_ENDPOINT, "r75");

export function getUiStateBadgeClasses(state: Batch15UiState): string {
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
