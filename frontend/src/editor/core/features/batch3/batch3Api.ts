export interface Batch3AuthConfig {
  tenantId: string;
  bearerToken: string;
  apiKey: string;
  baseUrl?: string;
}

export type PanelUiState =
  | "loading"
  | "empty"
  | "error"
  | "active"
  | "degraded"
  | "success";

export interface Batch3ApiErrorPayload {
  status: number;
  code: string;
  message: string;
  correlationId: string;
  retryAfterSeconds?: number;
  details?: Record<string, unknown>;
}

export class Batch3RequestError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly correlationId: string;
  public readonly retryAfterSeconds?: number;
  public readonly details?: Record<string, unknown>;

  constructor(payload: Batch3ApiErrorPayload) {
    super(payload.message);
    this.name = "Batch3RequestError";
    this.status = payload.status;
    this.code = payload.code;
    this.correlationId = payload.correlationId;
    this.retryAfterSeconds = payload.retryAfterSeconds;
    this.details = payload.details;
  }
}

export interface Batch3FetchOptions {
  method?: "GET" | "POST" | "PATCH" | "PUT" | "DELETE";
  body?: unknown;
  idempotencyKey?: string;
  correlationId?: string;
  signal?: AbortSignal;
}

function randomHexSegment(length: number): string {
  let result = "";
  for (let i = 0; i < length; i += 1) {
    result += Math.floor(Math.random() * 16).toString(16);
  }
  return result;
}

export function generateIdempotencyKey(prefix = "b3"): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.randomUUID === "function"
  ) {
    return `${prefix}-${crypto.randomUUID()}`;
  }
  return `${prefix}-${Date.now().toString(36)}-${randomHexSegment(12)}`;
}

export function generateCorrelationId(): string {
  if (
    typeof crypto !== "undefined" &&
    typeof crypto.randomUUID === "function"
  ) {
    return `corr-${crypto.randomUUID()}`;
  }
  return `corr-${Date.now().toString(36)}-${randomHexSegment(12)}`;
}

function defaultStatusMessage(
  status: number,
  retryAfterSeconds?: number,
): { code: string; message: string } {
  switch (status) {
    case 401:
      return {
        code: "UNAUTHORIZED",
        message:
          "Authentication required (401): verify your Bearer token or X-API-Key.",
      };
    case 403:
      return {
        code: "FORBIDDEN",
        message:
          "Access denied (403): your credentials do not permit this action for the selected tenant.",
      };
    case 409:
      return {
        code: "CONFLICT",
        message:
          "Version or idempotency conflict (409): the record was modified concurrently. Refresh and retry.",
      };
    case 429:
      return {
        code: "RATE_LIMITED",
        message: retryAfterSeconds
          ? `Rate limit exceeded (429): retry after ${retryAfterSeconds}s.`
          : "Rate limit exceeded (429): please wait before retrying.",
      };
    default:
      return {
        code: `HTTP_${status}`,
        message: `Request failed with HTTP ${status}.`,
      };
  }
}

export async function batch3Fetch<T>(
  path: string,
  auth: Batch3AuthConfig,
  options: Batch3FetchOptions = {},
): Promise<T> {
  const method = options.method ?? "GET";
  const correlationId = options.correlationId ?? generateCorrelationId();
  const idempotencyKey =
    options.idempotencyKey ?? generateIdempotencyKey(method.toLowerCase());
  const normalizedBase = (auth.baseUrl ?? "").replace(/\/+$/, "");
  const url = `${normalizedBase}${path}`;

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
  } else if (auth.apiKey.trim()) {
    headers["X-API-Key"] = auth.apiKey.trim();
  }
  if (auth.bearerToken.trim() && auth.apiKey.trim()) {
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
    const message =
      err instanceof Error ? err.message : "Network error while reaching API.";
    throw new Batch3RequestError({
      status: 0,
      code: "NETWORK_ERROR",
      message: `Network error: ${message}`,
      correlationId,
    });
  }

  const responseCorrelationId =
    response.headers.get("X-Correlation-Id") ?? correlationId;

  if (!response.ok) {
    const retryAfterHeader = response.headers.get("Retry-After");
    const parsedRetry = retryAfterHeader
      ? Number.parseInt(retryAfterHeader, 10)
      : Number.NaN;
    const retryAfterSeconds = Number.isFinite(parsedRetry)
      ? parsedRetry
      : undefined;
    const fallback = defaultStatusMessage(response.status, retryAfterSeconds);

    let parsedBody: Record<string, unknown> | undefined;
    try {
      const text = await response.text();
      if (text.trim()) {
        const json = JSON.parse(text) as unknown;
        if (json && typeof json === "object" && !Array.isArray(json)) {
          parsedBody = json as Record<string, unknown>;
        }
      }
    } catch {
      // Fall back to default structured status message.
    }

    const serverMessage =
      (typeof parsedBody?.message === "string" && parsedBody.message) ||
      (typeof parsedBody?.error === "string" && parsedBody.error) ||
      (typeof parsedBody?.detail === "string" && parsedBody.detail) ||
      undefined;

    const serverCode =
      (typeof parsedBody?.code === "string" && parsedBody.code) ||
      fallback.code;

    const combinedMessage = serverMessage
      ? `${fallback.message} (${serverMessage})`
      : fallback.message;

    throw new Batch3RequestError({
      status: response.status,
      code: serverCode,
      message: combinedMessage,
      correlationId: responseCorrelationId,
      retryAfterSeconds,
      details: parsedBody,
    });
  }

  if (response.status === 204) {
    return undefined as T;
  }

  const rawText = await response.text();
  if (!rawText.trim()) {
    return undefined as T;
  }

  return JSON.parse(rawText) as T;
}

export function extractListItems<T>(payload: unknown): T[] {
  if (Array.isArray(payload)) {
    return payload as T[];
  }
  if (payload && typeof payload === "object") {
    const record = payload as Record<string, unknown>;
    const candidateKeys = [
      "items",
      "data",
      "content",
      "results",
      "documents",
      "records",
    ];
    for (const key of candidateKeys) {
      if (Array.isArray(record[key])) {
        return record[key] as T[];
      }
    }
  }
  return [];
}

export function parseCsvStrings(raw: string): string[] {
  return raw
    .split(",")
    .map((part) => part.trim())
    .filter((part) => part.length > 0);
}

export function parseCsvNumbers(raw: string): number[] {
  if (!raw.trim()) {
    return [];
  }
  return raw
    .split(",")
    .map((part) => Number(part.trim()))
    .filter((num) => Number.isFinite(num));
}

export function safeJsonParse<T>(
  raw: string,
  fallback: T,
): { ok: true; value: T } | { ok: false; error: string } {
  if (!raw.trim()) {
    return { ok: true, value: fallback };
  }
  try {
    return { ok: true, value: JSON.parse(raw) as T };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Invalid JSON syntax.",
    };
  }
}

export function formatErrorMessage(err: unknown): string {
  if (err instanceof Batch3RequestError) {
    return `[${err.code}] ${err.message} (Correlation ID: ${err.correlationId})`;
  }
  if (err instanceof Error) {
    return err.message;
  }
  return "An unexpected error occurred.";
}

export function uiStateBadgeClasses(state: PanelUiState): string {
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
