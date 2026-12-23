import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R42BatesStampingPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Bates numbering"
      help="Order exhibits and enter the total source pages excluding slip sheets. The ZIP includes the stamped PDF and a CSV index."
      route="legal-bates-stamping-slip-sheets"
      versionField="expectedVersion"
      settings={{
        matterCode: "CASE-01",
        batesPrefix: "CASE",
        startNumber: 1,
        pageCount: 1,
        zeroPadWidth: 5,
        stampPosition: ["BOTTOM_RIGHT", "BOTTOM_LEFT", "TOP_RIGHT", "TOP_LEFT"],
        includeSlipSheets: true,
        status: ["QUEUED", "STAMPED", "VERIFIED", "REVOKED"],
      }}
      statuses={["QUEUED", "STAMPED", "VERIFIED", "REVOKED"]}
      maxFiles={32}
    ></DocumentPanel>
  );
}
