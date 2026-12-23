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
    label: "Certificate and signature bridge",
    Panel: loadPlatformPanel(
      modules,
      "CertEsignBridgePanel",
      "CertEsignBridgePanel",
    ),
  },
  {
    label: "Ephemeral processing",
    Panel: loadPlatformPanel(
      modules,
      "ZeroKnowledgeRamPanel",
      "ZeroKnowledgeRamPanel",
    ),
  },
  {
    label: "Air-gapped identity",
    Panel: loadPlatformPanel(
      modules,
      "AirGappedKeycloakPanel",
      "AirGappedKeycloakPanel",
    ),
  },
  {
    label: "Tenant authorization",
    Panel: loadPlatformPanel(
      modules,
      "R22RebacIsolationPanel",
      "R22RebacIsolationPanel",
    ),
  },
  {
    label: "AI routing and data protection",
    Panel: loadPlatformPanel(
      modules,
      "R38AiRouterDlpPanel",
      "R38AiRouterDlpPanel",
    ),
  },
] as const;

export default function Batch2PlatformPage() {
  return <EarlyPlatformBatchPage batch={2} panels={panels} />;
}
