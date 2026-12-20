export interface Batch4AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey: string;
}

export type Batch4UiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch4ApiError {
  status: number;
  code:
    | "UNAUTHORIZED"
    | "FORBIDDEN"
    | "CONFLICT"
    | "RATE_LIMITED"
    | "NETWORK_ERROR"
    | "HTTP_ERROR";
  message: string;
  correlationId: string;
  retryAfterSeconds?: number;
  details?: unknown;
}

export interface Batch4FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export interface Batch4FetchResult<T> {
  data: T;
  status: number;
  correlationId: string;
  degraded: boolean;
}

export const BATCH4_ENDPOINTS = {
  r16SdkGrants:
    "/api/v2/rj_stirling_pdf/frozen-v1-0-openapi-grpc-typed-client-sdks",
  r17StoragePartitions:
    "/api/v2/rj_stirling_pdf/postgres-object-store-partitioning-backup",
  r18E2eeVault:
    "/api/v2/rj_stirling_pdf/r08-zero-knowledge-e2ee-sensitive-vault-mode",
  r19Onboarding:
    "/api/v2/rj_stirling_pdf/zero-friction-importer-interactive-templates",
  r20Billing:
    "/api/v2/rj_stirling_pdf/stripe-usage-metering-self-serve-billing",
} as const;

export function generateIdempotencyKey(prefix = "b4"): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.randomUUID === "function"
  ) {
    return `${prefix}-${crypto.randomUUID()}`;
  }
  const rand = Math.random().toString(36).slice(2, 12);
  return `${prefix}-${Date.now().toString(36)}-${rand}`;
}

export function generateCorrelationId(): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.randomUUID === "function"
  ) {
    return `corr-${crypto.randomUUID()}`;
  }
  return `corr-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

export function isBatch4ApiError(err: unknown): err is Batch4ApiError {
  return (
    typeof err === "object" &&
    err !== null &&
    "status" in err &&
    "code" in err &&
    "message" in err &&
    "correlationId" in err
  );
}

export function extractList<T>(payload: unknown): T[] {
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

function classifyError(
  status: number,
  rawMessage: string,
  correlationId: string,
  retryAfterHeader: string | null,
  details?: unknown,
): Batch4ApiError {
  const retryAfterSeconds = retryAfterHeader
    ? Number.parseInt(retryAfterHeader, 10)
    : undefined;
  const parsedRetry = Number.isFinite(retryAfterSeconds)
    ? retryAfterSeconds
    : undefined;

  if (status === 401) {
    return {
      status,
      code: "UNAUTHORIZED",
      message:
        rawMessage ||
        "Authentication required (401). Provide a valid Bearer token or X-API-Key.",
      correlationId,
      details,
    };
  }
  if (status === 403) {
    return {
      status,
      code: "FORBIDDEN",
      message:
        rawMessage ||
        "Access denied (403). Your credentials lack permission for this tenant or action.",
      correlationId,
      details,
    };
  }
  if (status === 409) {
    return {
      status,
      code: "CONFLICT",
      message:
        rawMessage ||
        "Version conflict (409). Refresh the list and retry with the latest expectedVersion.",
      correlationId,
      details,
    };
  }
  if (status === 429) {
    return {
      status,
      code: "RATE_LIMITED",
      message:
        rawMessage ||
        `Rate limit exceeded (429).${parsedRetry ? ` Retry after ${parsedRetry}s.` : " Please wait and retry."}`,
      correlationId,
      retryAfterSeconds: parsedRetry,
      details,
    };
  }
  return {
    status,
    code: "HTTP_ERROR",
    message: rawMessage || `Request failed with HTTP ${status}.`,
    correlationId,
    details,
  };
}

export async function batch4Fetch<T>(
  url: string,
  auth: Batch4AuthConfig,
  options: Batch4FetchOptions = {},
): Promise<Batch4FetchResult<T>> {
  const method = options.method ?? "GET";
  const correlationId = options.correlationId ?? generateCorrelationId();
  const idempotencyKey =
    options.idempotencyKey ?? generateIdempotencyKey(method.toLowerCase());

  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    "X-Tenant-Id": auth.tenantId.trim() || "default",
    "Idempotency-Key": idempotencyKey,
    "X-Correlation-Id": correlationId,
  };

  if (auth.bearerToken.trim()) {
    headers["Authorization"] = `Bearer ${auth.bearerToken.trim()}`;
  }
  if (auth.apiKey.trim()) {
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
  } catch (err) {
    const networkError: Batch4ApiError = {
      status: 0,
      code: "NETWORK_ERROR",
      message:
        err instanceof Error
          ? err.message
          : "Network error communicating with backend.",
      correlationId,
    };
    throw networkError;
  }

  const responseCorrelationId =
    response.headers.get("X-Correlation-Id") || correlationId;
  const degradedHeader =
    response.headers.get("X-Degraded-Mode") === "true" ||
    response.headers.get("X-Service-State")?.toLowerCase() === "degraded";

  const text = await response.text();
  let parsed: unknown = undefined;
  if (text) {
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = text;
    }
  }

  if (!response.ok) {
    let message = "";
    if (parsed && typeof parsed === "object") {
      const obj = parsed as Record<string, unknown>;
      const candidate = obj.message ?? obj.error ?? obj.detail ?? obj.title;
      if (typeof candidate === "string") {
        message = candidate;
      }
    } else if (typeof parsed === "string") {
      message = parsed;
    }
    throw classifyError(
      response.status,
      message,
      responseCorrelationId,
      response.headers.get("Retry-After"),
      parsed,
    );
  }

  const bodyDegraded =
    typeof parsed === "object" &&
    parsed !== null &&
    ((parsed as Record<string, unknown>).degraded === true ||
      String((parsed as Record<string, unknown>).state ?? "").toUpperCase() ===
        "DEGRADED");

  return {
    data: (parsed === undefined ? null : parsed) as T,
    status: response.status,
    correlationId: responseCorrelationId,
    degraded: degradedHeader || bodyDegraded,
  };
}

export function getUiStateBadgeClasses(state: Batch4UiState): string {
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
