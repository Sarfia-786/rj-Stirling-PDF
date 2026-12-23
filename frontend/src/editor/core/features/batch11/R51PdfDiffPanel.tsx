import DocumentPanel, {
  type Auth,
  digest,
} from "@editor/features/documents/DocumentPanel";
export default function R51PdfDiffPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Compare PDFs"
      help="Choose the original first and the revision second. The report pairs corresponding pages and marks changed areas."
      route="pixel-structural-pdf-diff-comparator"
      versionField="expectedVersion"
      settings={{
        diffMode: ["HYBRID_PIXEL_STRUCTURAL", "PIXEL_ONLY", "STRUCTURAL_DOM"],
        renderDpi: 144,
        tolerancePct: 0,
        status: ["QUEUED", "DIFFED", "CLEAN", "CHANGED"],
      }}
      statuses={["QUEUED", "DIFFED", "CLEAN", "CHANGED"]}
      maxFiles={2}
      prepare={async (files, editing) => {
        if (editing) {
          const keep: Record<string, string> = {};
          return keep;
        }
        if (files.length !== 2) throw new Error("Select two PDFs.");
        return {
          baselineDocSha256: await digest(await files[0].arrayBuffer()),
          candidateDocSha256: await digest(await files[1].arrayBuffer()),
        };
      }}
    ></DocumentPanel>
  );
}
