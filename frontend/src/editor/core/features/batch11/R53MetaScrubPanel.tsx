import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R53MetaScrubPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Scrub document data"
      help="Standard uses the switches. Paranoid also removes metadata, actions and files. Forensic removes non-form annotations too."
      route="metadata-xmp-js-embedded-file-scrub"
      versionField="expectedVersion"
      settings={{
        profileName: "External sharing",
        scrubLevel: ["STANDARD", "PARANOID", "FORENSIC_ZERO"],
        stripXmp: true,
        stripJavascript: true,
        stripEmbeddedFiles: true,
        stripAnnotations: false,
        status: ["ACTIVE", "VERIFIED", "REVOKED"],
      }}
      statuses={["ACTIVE", "VERIFIED", "REVOKED"]}
    ></DocumentPanel>
  );
}
