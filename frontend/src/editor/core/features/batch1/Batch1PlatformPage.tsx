import EarlyPlatformBatchPage, {
  type EarlyPanelProps,
} from "@editor/features/platform/EarlyPlatformBatchPage";
import {
  loadPlatformPanel,
  type PlatformPanelModule,
} from "@editor/features/platform/loadPlatformPanel";

const modules = import.meta.glob<PlatformPanelModule<EarlyPanelProps>>(
  "./*Panel.tsx",
);
const panels = [
  {
    label: "PDF operation jobs",
    Panel: loadPlatformPanel(
      modules,
      "HighThroughputSidecarPanel",
      "HighThroughputSidecarPanel",
    ),
  },
  {
    label: "OCR redaction",
    Panel: loadPlatformPanel(
      modules,
      "R34OcrRedactionPanel",
      "R34OcrRedactionPanel",
    ),
  },
  {
    label: "Visual pipelines",
    Panel: loadPlatformPanel(
      modules,
      "VisualPipelineBuilderPanel",
      "VisualPipelineBuilderPanel",
    ),
  },
  {
    label: "PDF/A-3 validation",
    Panel: loadPlatformPanel(
      modules,
      "PdfA3ValidatorPanel",
      "PdfA3ValidatorPanel",
    ),
  },
  {
    label: "Batch stamping and merge",
    Panel: loadPlatformPanel(
      modules,
      "BatchWatermarkBatesPanel",
      "BatchWatermarkBatesPanel",
    ),
  },
] as const;

export default function Batch1PlatformPage() {
  return <EarlyPlatformBatchPage batch={1} panels={panels} />;
}
