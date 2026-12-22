export interface Batch5AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey: string;
  baseUrl?: string;
}

export type Batch5UiStatus =
  | "idle"
  | "loading"
  | "empty"
  | "active"
  | "degraded"
  | "error"
  | "success";

export interface Batch5Response<T> {
  data: T;
  status: number;
  correlationId: string;
  idempotencyKey: string;
  degraded: boolean;
}

export interface Batch5FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

export class Batch5ApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly correlationId: string;
  public readonly retryAfterSeconds?: number;
  public readonly degraded: boolean;
  public readonly details?: unknown;

  constructor(params: {
    message: string;
    status: number;
    code: string;
    correlationId: string;
    retryAfterSeconds?: number;
    degraded?: boolean;
    details?: unknown;
  }) {
    super(params.message);
    this.name = "Batch5ApiError";
    this.status = params.status;
    this.code = params.code;
    this.correlationId = params.correlationId;
    this.retryAfterSeconds = params.retryAfterSeconds;
    this.degraded = Boolean(params.degraded);
    this.details = params.details;
  }
}

function randomToken(): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.randomUUID === "function"
  ) {
    return crypto.randomUUID();
  }
  const rand = Math.random().toString(36).slice(2, 12);
  return `${Date.now().toString(36)}-${rand}`;
}

export function generateIdempotencyKey(prefix = "b5-idem"): string {
  return `${prefix}-${randomToken()}`;
}

export function generateCorrelationId(prefix = "b5-corr"): string {
  return `${prefix}-${randomToken()}`;
}

export function buildBatch5Headers(
  auth: Batch5AuthConfig,
  options?: {
    idempotencyKey?: string;
    correlationId?: string;
  },
): {
  headers: Record<string, string>;
  idempotencyKey: string;
  correlationId: string;
} {
  const idempotencyKey = options?.idempotencyKey ?? generateIdempotencyKey();
  const correlationId = options?.correlationId ?? generateCorrelationId();

  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    "Idempotency-Key": idempotencyKey,
    "X-Correlation-Id": correlationId,
  };

  const tenant = auth.tenantId.trim();
  if (tenant.length > 0) {
    headers["X-Tenant-Id"] = tenant;
  }

  const bearer = auth.bearerToken.trim();
  if (bearer.length > 0) {
    headers["Authorization"] = bearer.toLowerCase().startsWith("bearer ")
      ? bearer
      : `Bearer ${bearer}`;
  }

  const apiKey = auth.apiKey.trim();
  if (apiKey.length > 0) {
    headers["X-API-Key"] = apiKey;
  }

  return { headers, idempotencyKey, correlationId };
}

function parseErrorPayload(rawText: string): {
  message?: string;
  code?: string;
  details?: unknown;
} {
  if (!rawText.trim()) {
    return {};
  }
  try {
    const parsed = JSON.parse(rawText) as Record<string, unknown>;
    const message =
      typeof parsed.message === "string"
        ? parsed.message
        : typeof parsed.error === "string"
          ? parsed.error
          : typeof parsed.detail === "string"
            ? parsed.detail
            : undefined;
    const code = typeof parsed.code === "string" ? parsed.code : undefined;
    return { message, code, details: parsed };
  } catch {
    return { message: rawText.slice(0, 300) };
  }
}

function buildStructuredHttpError(
  status: number,
  rawText: string,
  correlationId: string,
  retryAfterHeader: string | null,
): Batch5ApiError {
  const parsed = parseErrorPayload(rawText);
  const retryAfterNum = retryAfterHeader
    ? Number.parseInt(retryAfterHeader, 10)
    : Number.NaN;
  const retryAfterSeconds = Number.isFinite(retryAfterNum)
    ? retryAfterNum
    : undefined;

  switch (status) {
    case 401:
      return new Batch5ApiError({
        status,
        code: parsed.code ?? "UNAUTHORIZED",
        correlationId,
        degraded: false,
        details: parsed.details,
        message:
          parsed.message ??
          "401 Unauthorized: Provide a valid Bearer token or X-API-Key for this tenant.",
      });
    case 403:
      return new Batch5ApiError({
        status,
        code: parsed.code ?? "FORBIDDEN",
        correlationId,
        degraded: false,
        details: parsed.details,
        message:
          parsed.message ??
          "403 Forbidden: Your credentials lack permission for this tenant or resource.",
      });
    case 409:
      return new Batch5ApiError({
        status,
        code: parsed.code ?? "CONFLICT",
        correlationId,
        degraded: false,
        details: parsed.details,
        message:
          parsed.message ??
          "409 Conflict: Version mismatch (expectedVersion stale) or duplicate resource key. Refresh and retry.",
      });
    case 429:
      return new Batch5ApiError({
        status,
        code: parsed.code ?? "RATE_LIMITED",
        correlationId,
        retryAfterSeconds,
        degraded: true,
        details: parsed.details,
        message:
          parsed.message ??
          `429 Rate Limited: Too many requests.${retryAfterSeconds ? ` Retry after ${retryAfterSeconds}s.` : " Please back off and retry."}`,
      });
    default: {
      const isDegraded = status >= 500;
      return new Batch5ApiError({
        status,
        code:
          parsed.code ?? (isDegraded ? "SERVICE_DEGRADED" : `HTTP_${status}`),
        correlationId,
        retryAfterSeconds,
        degraded: isDegraded,
        details: parsed.details,
        message:
          parsed.message ??
          (isDegraded
            ? `${status} Service Degraded: Upstream dependency is temporarily unavailable.`
            : `Request failed with HTTP ${status}.`),
      });
    }
  }
}

export async function batch5Fetch<T>(
  path: string,
  auth: Batch5AuthConfig,
  options: Batch5FetchOptions = {},
): Promise<Batch5Response<T>> {
  const method = options.method ?? "GET";
  const { headers, idempotencyKey, correlationId } = buildBatch5Headers(auth, {
    idempotencyKey: options.idempotencyKey,
    correlationId: options.correlationId,
  });

  const base = auth.baseUrl ? auth.baseUrl.replace(/\/+$/, "") : "";
  const url = `${base}${path}`;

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
    const reason = err instanceof Error ? err.message : "Network error";
    throw new Batch5ApiError({
      status: 0,
      code: "NETWORK_ERROR",
      correlationId,
      degraded: true,
      message: `Network unreachable or request aborted: ${reason}`,
    });
  }

  const responseCorrelationId =
    response.headers.get("X-Correlation-Id") ?? correlationId;
  const degradedHeader =
    response.headers.get("X-Service-Degraded") === "true" ||
    response.headers.get("X-Degraded") === "true";

  if (!response.ok) {
    const errorText = await response.text().catch(() => "");
    throw buildStructuredHttpError(
      response.status,
      errorText,
      responseCorrelationId,
      response.headers.get("Retry-After"),
    );
  }

  if (response.status === 204) {
    return {
      data: undefined as T,
      status: response.status,
      correlationId: responseCorrelationId,
      idempotencyKey,
      degraded: degradedHeader,
    };
  }

  const text = await response.text();
  let data: T;
  if (!text.trim()) {
    data = undefined as T;
  } else {
    try {
      data = JSON.parse(text) as T;
    } catch {
      data = text as unknown as T;
    }
  }

  return {
    data,
    status: response.status,
    correlationId: responseCorrelationId,
    idempotencyKey,
    degraded: degradedHeader,
  };
}

export function extractList<T>(payload: unknown): T[] {
  if (Array.isArray(payload)) {
    return payload as T[];
  }
  if (payload && typeof payload === "object") {
    const record = payload as Record<string, unknown>;
    if (Array.isArray(record.items)) {
      return record.items as T[];
    }
    if (Array.isArray(record.data)) {
      return record.data as T[];
    }
    if (Array.isArray(record.content)) {
      return record.content as T[];
    }
    if (Array.isArray(record.results)) {
      return record.results as T[];
    }
  }
  return [];
}

export function getUiStatusBadgeClasses(status: Batch5UiStatus): string {
  switch (status) {
    case "loading":
      return "bg-blue-100 text-blue-800 border-blue-300";
    case "empty":
      return "bg-slate-100 text-slate-700 border-slate-300";
    case "active":
      return "bg-indigo-100 text-indigo-800 border-indigo-300";
    case "degraded":
      return "bg-amber-100 text-amber-900 border-amber-300";
    case "error":
      return "bg-red-100 text-red-800 border-red-300";
    case "success":
      return "bg-emerald-100 text-emerald-800 border-emerald-300";
    default:
      return "bg-gray-100 text-gray-700 border-gray-300";
  }
}
