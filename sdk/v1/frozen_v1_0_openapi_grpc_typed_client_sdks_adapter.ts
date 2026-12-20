/**
 * Canonical TypeScript contract adapter for R43-F16:
 * Frozen v1.0 OpenAPI/gRPC & Typed Client SDKs.
 */
export const R43_F16_PRIMARY_ROUTE =
  "/api/v2/rj_stirling_pdf/frozen-v1-0-openapi-grpc-typed-client-sdks";
export const R43_F16_ALIAS_ROUTE = "/api/v2/rj_stirling_pdf/sdk-grants";
export const R43_F16_EVENT_TYPE =
  "com.signet.r43.frozen_v1_0_openapi_grpc_typed_client_sdks.v1";

export interface CreateSdkGrantInput {
  clientName: string;
  sdkLanguage: "typescript" | "python" | "java" | "go" | "csharp";
  apiVersion: "v1.0";
  scopes: string[];
  ttlDays: number;
}

export interface SdkApiKeyGrant {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  clientName: string;
  sdkLanguage: string;
  apiVersion: string;
  contractSha256: string;
  grantKeyHashSha256: string;
  scopes: string[];
  status: "ACTIVE" | "REVOKED";
  revokeReason: string | null;
  expiresAt: string;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export async function createSdkGrant(
  baseUrl: string,
  authHeader: string,
  idempotencyKey: string,
  payload: CreateSdkGrantInput
): Promise<{ data: SdkApiKeyGrant; issuedGrantKeyOnce?: string; idempotentReplay: boolean }> {
  const res = await fetch(`${baseUrl}${R43_F16_PRIMARY_ROUTE}`, {
    method: "POST",
    headers: {
      Authorization: authHeader,
      "Idempotency-Key": idempotencyKey,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    throw new Error(`R43-F16 create grant failed with HTTP ${res.status}`);
  }
  return res.json();
}
