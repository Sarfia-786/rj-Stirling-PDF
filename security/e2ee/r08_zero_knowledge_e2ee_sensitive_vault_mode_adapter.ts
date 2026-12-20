/**
 * Canonical TypeScript contract adapter for R43-F18:
 * R08 Zero-Knowledge E2EE Sensitive Vault Mode.
 */
export const R43_F18_PRIMARY_ROUTE =
  "/api/v2/rj_stirling_pdf/r08-zero-knowledge-e2ee-sensitive-vault-mode";
export const R43_F18_ALIAS_ROUTE = "/api/v2/rj_stirling_pdf/e2ee-vault";
export const R43_F18_EVENT_TYPE =
  "com.signet.r43.r08_zero_knowledge_e2ee_sensitive_vault_mode.v1";

export interface RelationTuple {
  subjectId: string;
  relation: "OWNER" | "EDITOR" | "VIEWER";
}

export interface CreateE2eeVaultInput {
  vaultName: string;
  ciphertextB64: string;
  ivB64: string;
  aadTag: string;
  keyFingerprintSha256: string;
  relationTuples: RelationTuple[];
}

export interface E2eeVaultRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  vaultName: string;
  ciphertextB64: string;
  ivB64: string;
  aadTag: string;
  keyFingerprintSha256: string;
  ciphertextSha256: string;
  chainPrevHash: string;
  chainEntryHash: string;
  relationTuples: RelationTuple[];
  degradedMode: boolean;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export async function storeEncryptedVault(
  baseUrl: string,
  authHeader: string,
  idempotencyKey: string,
  payload: CreateE2eeVaultInput
): Promise<{ data: E2eeVaultRecord; idempotentReplay: boolean }> {
  const res = await fetch(`${baseUrl}${R43_F18_PRIMARY_ROUTE}`, {
    method: "POST",
    headers: {
      Authorization: authHeader,
      "Idempotency-Key": idempotencyKey,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    throw new Error(`R43-F18 store vault failed with HTTP ${res.status}`);
  }
  return res.json();
}
