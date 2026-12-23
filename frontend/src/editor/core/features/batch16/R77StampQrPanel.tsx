import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R77StampQrPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Stamp and seal library"
      help="Use {date}, {timestamp} and {user} in an approved stamp or QR payload."
      route="custom-stamp-qr-seal-library"
      versionField="expectedVersion"
      settings={{
        assetName: "Approval",
        assetType: ["QR_CODE", "RUBBER_STAMP", "CORPORATE_SEAL", "WATERMARK"],
        payloadTemplate: "Approved by {user}",
        opacityPercent: 100,
        includeTimestamp: true,
        status: ["APPROVED", "DRAFT", "DEPRECATED", "REVOKED"],
      }}
      statuses={["APPROVED", "DRAFT", "DEPRECATED", "REVOKED"]}
    ></DocumentPanel>
  );
}
