export const R28_LIGHTRAG_PRIMARY_PATH =
  "/api/v2/rj_stirling_pdf/r42-lightrag-multi-hop-context-enrichment";
export const R28_LIGHTRAG_ALIAS_PATH = "/api/v2/rj_stirling_pdf/lightrag";

export interface GraphEdge {
  from: string;
  to: string;
}

export interface LightRagContextRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  graphName: string;
  entitySeed: string;
  maxHops: number;
  contextQuery: string;
  edges: GraphEdge[];
  subgraphSha256: string;
  reachableNodes: string[];
  status: "ACTIVE" | "ARCHIVED" | "DEGRADED";
  degradedMode: boolean;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}
