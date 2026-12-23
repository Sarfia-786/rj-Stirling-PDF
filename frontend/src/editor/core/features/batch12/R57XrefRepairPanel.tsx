import DocumentPanel, {
  type Auth,
  digest,
} from "@editor/features/documents/DocumentPanel";
export default function R57XrefRepairPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Rebuild PDF references"
      help="Select a source before creating a record. The recovery log lists omitted pages. Linearization requires qpdf."
      route="corrupt-truncated-pdf-xref-repair"
      versionField="version"
      settings={{
        repairMode: [
          "XREF_REBUILD",
          "STREAM_RECOVER",
          "TRUNCATION_SALVAGE",
          "DEEP_HEURISTIC",
        ],
        linearizeOutput: false,
      }}
      statuses={["QUEUED", "REPAIRED", "PARTIAL", "UNRECOVERABLE"]}
      prepare={async (files, editing) => {
        if (!editing && !files.length) throw new Error("Select a source PDF.");
        return {
          recoveredObjectsCount: 0,
          ...(!editing
            ? { sourceDocSha256: await digest(await files[0].arrayBuffer()) }
            : {}),
        };
      }}
    ></DocumentPanel>
  );
}
