/**
 * Canonical TypeScript contract adapter for R43-F12:
 * Typed MCP Server & Tool-Schema Contract.
 */
export const R43_F12_PRIMARY_ROUTE =
  "/api/v2/rj_stirling_pdf/typed-mcp-server-tool-schema-contract";
export const R43_F12_ALIAS_ROUTE = "/api/v2/rj_stirling_pdf/mcp-tools";
export const R43_F12_EVENT_TYPE =
  "com.signet.r43.typed_mcp_server_tool_schema_contract.v1";

export interface McpToolChainStep {
  stepId: string;
  toolName: string;
  dependsOn: string[];
}

export interface InvokeMcpToolInput {
  toolName: "pdf.merge" | "pdf.redact" | "pdf.sign" | "pdf.ocr";
  schemaVersion: "1.0";
  parameters: Record<string, unknown>;
  requiresApproval: boolean;
  toolChain?: McpToolChainStep[];
}

export interface McpToolInvocation {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  toolName: string;
  schemaVersion: string;
  parameters: Record<string, unknown>;
  payloadSha256: string;
  capabilityTokenHmac: string;
  requiresApproval: boolean;
  approvalStatus: "PENDING_APPROVAL" | "EXECUTED" | "REJECTED";
  approvedBy: string | null;
  decisionReason: string | null;
  executionOrder: string[];
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export async function invokeMcpTool(
  baseUrl: string,
  authHeader: string,
  idempotencyKey: string,
  payload: InvokeMcpToolInput
): Promise<{ data: McpToolInvocation; idempotentReplay: boolean }> {
  const res = await fetch(`${baseUrl}${R43_F12_PRIMARY_ROUTE}`, {
    method: "POST",
    headers: {
      Authorization: authHeader,
      "Idempotency-Key": idempotencyKey,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    throw new Error(`R43-F12 invoke failed with HTTP ${res.status}`);
  }
  return res.json();
}
