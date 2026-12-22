export const R31_HELM_PRIMARY_PATH =
  "/api/v2/rj_stirling_pdf/air-gapped-sovereign-docker-helm-bundle";
export const R31_HELM_ALIAS_PATH = "/api/v2/rj_stirling_pdf/helm-bundle";

export interface HelmBundleRecord {
  id: string;
  tenantId: string;
  releaseName: string;
  chartVersion: string;
  imageDigest: string;
  airGapped: boolean;
  registryMirror: string;
  bundleSha256: string;
  status: "VALIDATED" | "PACKAGED" | "DEPLOYED" | "REVOKED";
  version: number;
  createdAt: string;
  updatedAt: string;
}
