import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R66PageCleanPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Clean scanned pages"
      help="Deskew and remove blanks and duplicates. Annotated pages stay intact. The ZIP includes a page map."
      route="multi-page-blank-skew-dupe-cleaner"
      versionField="expectedVersion"
      settings={{
        profileName: "Scans",
        blankThresholdPct: 99,
        maxSkewDegrees: 7,
        dedupMode: ["EXACT_SHA256", "PERCEPTUAL_PHASH", "DISABLED"],
        dropBlankPages: true,
        status: ["ACTIVE", "DRAFT", "COMPLETED", "ARCHIVED"],
      }}
      statuses={["ACTIVE", "DRAFT", "COMPLETED", "ARCHIVED"]}
    ></DocumentPanel>
  );
}
