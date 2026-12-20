/**
 * Canonical TypeScript contract adapter for R43-F23:
 * R37 Embedded Analytics & Executive Dashboards.
 */
export const R43_F23_PRIMARY_ROUTE =
  "/api/v2/rj_stirling_pdf/r37-embedded-analytics-executive-dashboards";
export const R43_F23_ALIAS_ROUTE = "/api/v2/rj_stirling_pdf/analytics-dashboards";
export const R43_F23_EVENT_TYPE =
  "com.signet.r43.r37_embedded_analytics_executive_dashboards.v1";

export interface CreateScheduleInput {
  dashboardKey: string;
  title: string;
  cronSchedule: string;
  widgetCount: number;
  ttlMinutes: number;
}

export interface ReportScheduleRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  dashboardKey: string;
  title: string;
  cronSchedule: string;
  widgetCount: number;
  ttlMinutes: number;
  status: "ACTIVE" | "PAUSED";
  lastEmbedJti: string | null;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}
