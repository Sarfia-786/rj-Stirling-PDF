import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R63BinderPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Assemble a closing binder"
      help="Arrange files before saving. Signed originals are retained as attachments."
      route="portfolio-closing-binder-assembler"
      versionField="version"
      settings={{
        binderTitle: "Closing documents",
        binderMode: ["MERGED_INDEXED", "PDF_PORTFOLIO", "HYPERLINKED_ZIP"],
        includeBatesIndex: true,
        includeCoverTabs: true,
      }}
      statuses={["DRAFT", "ASSEMBLED", "SEALED", "ARCHIVED"]}
      maxFiles={32}
      prepare={async (files) => {
        if (!files.length)
          throw new Error("Choose the documents for the binder.");
        return { documentCount: files.length };
      }}
    ></DocumentPanel>
  );
}
