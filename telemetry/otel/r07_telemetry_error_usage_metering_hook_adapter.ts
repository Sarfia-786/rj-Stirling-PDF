/**
 * Canonical TypeScript contract adapter for R43-F11:
 * R07 Telemetry, Error & Usage Metering Hook.
 */
export const R43_F11_PRIMARY_ROUTE =
  "/api/v2/rj_stirling_pdf/r07-telemetry-error-usage-metering-hook";
export const R43_F11_ALIAS_ROUTE = "/api/v2/rj_stirling_pdf/telemetry-slo";
export const R43_F11_EVENT_TYPE =
  "com.signet.r43.r07_telemetry_error_usage_metering_hook.v1";

export interface CreateTelemetryWindowInput {
  serviceName: string;
  windowMinutes: number;
  errorRateBudget: number;
  p95LatencyBudgetMs: number;
  sampleRate: number;
  observedLatencyMs: number;
  errorCount: number;
  requestCount: number;
  costAnomaly: boolean;
}

export interface UpdateTelemetryWindowInput {
  expectedVersion: number;
  observedLatencyMs: number;
  errorCount: number;
  requestCount: number;
  costAnomaly: boolean;
}

export interface TelemetrySloWindow {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  serviceName: string;
  windowMinutes: number;
  errorRateBudget: number;
  p95LatencyBudgetMs: number;
  baseSampleRate: number;
  effectiveSampleRate: number;
  observedLatencyMs: number;
  errorCount: number;
  requestCount: number;
  traceRetained: boolean;
  retentionReason: string;
  sloBreached: boolean;
  degradedMode: boolean;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export async function createTelemetryWindow(
  baseUrl: string,
  authHeader: string,
  idempotencyKey: string,
  payload: CreateTelemetryWindowInput
): Promise<{ data: TelemetrySloWindow; idempotentReplay: boolean }> {
  const res = await fetch(`${baseUrl}${R43_F11_PRIMARY_ROUTE}`, {
    method: "POST",
    headers: {
      Authorization: authHeader,
      "Idempotency-Key": idempotencyKey,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    throw new Error(`R43-F11 create failed with HTTP ${res.status}`);
  }
  return res.json();
}
