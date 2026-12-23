import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R58TocBookmarkPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Add a linked table of contents"
      help="Use {{title}}, {{chapter}}, {{page}}, {{pages}} and {{org}}. Automatic detection ranks the largest heading on each page."
      route="header-footer-toc-auto-bookmark"
      versionField="version"
      settings={{
        templateName: "Contents",
        headerPattern: "{{chapter}}",
        footerPattern: "Page {{page}} of {{pages}}",
        tocDepth: 3,
        autoDetectHeadings: true,
      }}
      statuses={["DRAFT", "ACTIVE", "ARCHIVED"]}
    ></DocumentPanel>
  );
}
