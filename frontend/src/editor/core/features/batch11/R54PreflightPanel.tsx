import DocumentPanel, {
  type Auth,
} from "@editor/features/documents/DocumentPanel";
export default function R54PreflightPanel({ auth }: { auth: Auth }) {
  return (
    <DocumentPanel
      key={auth.tenantId}
      auth={auth}
      title="Print imposition"
      help="Create raster print sheets with trim and bleed boxes. Choose 150\u2013600 DPI under 16 megapixels per page. Verify press compliance separately."
      route="booklet-n-up-crop-print-preflight"
      versionField="expectedVersion"
      settings={{
        jobName: "Print run",
        impositionMode: ["BOOKLET_SADDLE", "NUP_2X1", "NUP_2X2", "CROP_BLEED"],
        bleedMm: 3,
        colorSpace: ["SRGB", "GRAYSCALE", "CMYK_PDFX4", "CMYK_PDFX1A"],
        minImageDpi: 150,
      }}
      statuses={["READY", "PASSED", "FAILED"]}
      perItemUsage
    ></DocumentPanel>
  );
}
