export const R35_AGENT_PRIMARY_PATH =
  "/api/v2/rj_stirling_pdf/self-optimizing-autonomous-domain-agent-v2";
export const R35_AGENT_ALIAS_PATH = "/api/v2/rj_stirling_pdf/domain-agent-v2";

export interface DomainAgentRecord {
  id: string;
  tenantId: string;
  agentName: string;
  goalPrompt: string;
  maxIterations: number;
  targetLatencyMs: number;
  baselineLatencyMs: number;
  observedLatencyMs: number;
  improvementPct: number;
  degradedMode: boolean;
  status: "ACTIVE" | "OPTIMIZING" | "PAUSED" | "DEGRADED" | "COMPLETED";
  planSha256: string;
  version: number;
  createdAt: string;
  updatedAt: string;
}
