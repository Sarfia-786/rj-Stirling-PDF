export const R26_EMAIL_PRIMARY_PATH =
  "/api/v2/rj_stirling_pdf/r25-branded-email-edge-inbound-reply-pipe";
export const R26_EMAIL_ALIAS_PATH = "/api/v2/rj_stirling_pdf/email-edge";

export interface EmailMessageRecord {
  id: string;
  tenantId: string;
  idempotencyKey: string;
  fromAddress: string;
  toAddress: string;
  subject: string;
  templateKey: string;
  bodyText: string;
  messageSha256: string;
  replySignatureHmac: string;
  direction: "OUTBOUND" | "INBOUND";
  status: "QUEUED" | "SENT" | "DELIVERED" | "REPLIED" | "BOUNCED" | "FAILED";
  degradedMode: boolean;
  payloadSha256: string;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface CreateEmailPayload {
  fromAddress: string;
  toAddress: string;
  subject: string;
  templateKey: string;
  bodyText: string;
  direction?: "OUTBOUND" | "INBOUND";
}
