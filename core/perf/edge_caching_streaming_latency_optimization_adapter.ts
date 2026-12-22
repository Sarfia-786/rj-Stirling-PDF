/**
 * Canonical TypeScript contract adapter for R43-F21:
 * Edge Caching, Streaming & Latency Optimization.
 */
export const R43_F21_PRIMARY_ROUTE =
  "/api/v2/rj_stirling_pdf/edge-caching-streaming-latency-optimization";
export const R43_F21_ALIAS_ROUTE = "/api/v2/rj_stirling_pdf/perf-cache";
export const R43_F21_EVENT_TYPE =
  "com.signet.r43.edge_caching_streaming_latency_optimization.v1";

export interface CreatePerfBenchmarkInput {
  cacheKey: string;
  routePattern: string;
  ttlSeconds: number;
  baselineP95Ms: number;
  observedP95Ms: number;
}

export interface PerfBenchmarkRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  cacheKey: string;
  routePattern: string;
  ttlSeconds: number;
  baselineP95Ms: number;
  observedP95Ms: number;
  reductionPct: number;
  etagSha256: string;
  coalescedHits: number;
  status: "OPTIMIZED" | "DEGRADED";
  degradedMode: boolean;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}
