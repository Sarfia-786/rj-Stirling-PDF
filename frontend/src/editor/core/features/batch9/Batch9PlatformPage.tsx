import { useLocation, useNavigate } from "react-router-dom";
import { useState } from "react";
import type { Batch9AuthConfig } from "@editor/features/batch9/batch9Api";
import {
  loadPlatformPanel,
  type PlatformPanelModule,
} from "@editor/features/platform/loadPlatformPanel";

const panelModules = import.meta.glob<
  PlatformPanelModule<{ auth: Batch9AuthConfig }>
>("./*Panel.tsx");
const R41StreamRasterRedactPanel = loadPlatformPanel(
  panelModules,
  "R41StreamRasterRedactPanel",
  "R41StreamRasterRedactPanel",
);
const R42BatesStampingPanel = loadPlatformPanel(
  panelModules,
  "R42BatesStampingPanel",
  "R42BatesStampingPanel",
);
const R43WasmOpfsPanel = loadPlatformPanel(
  panelModules,
  "R43WasmOpfsPanel",
  "R43WasmOpfsPanel",
);
const R44PiiBridgePanel = loadPlatformPanel(
  panelModules,
  "R44PiiBridgePanel",
  "R44PiiBridgePanel",
);
const R45VeraPdfPanel = loadPlatformPanel(
  panelModules,
  "R45VeraPdfPanel",
  "R45VeraPdfPanel",
);

type Batch9TabId = "r41" | "r42" | "r43" | "r44" | "r45";

interface TabSpec {
  id: Batch9TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: "r41", code: "R43-F41", label: "Stream+Raster Redact" },
  { id: "r42", code: "R43-F42", label: "Bates Stamping" },
  { id: "r43", code: "R43-F43", label: "WASM+OPFS Mode" },
  { id: "r44", code: "R43-F44", label: "PII Redaction Bridge" },
  { id: "r45", code: "R43-F45", label: "VeraPDF PDF/A" },
];

export function Batch9PlatformPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const activeTab =
    TABS.find(
      (tab) => tab.id === location.pathname.split("/").filter(Boolean).at(-1),
    )?.id ?? TABS[0].id;
  const [auth, setAuth] = useState<Batch9AuthConfig>({
    tenantId: "default-tenant",
    bearerToken: "",
  });

  const handleAuthField = (field: keyof Batch9AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch9-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1
          id="batch9-page-title"
          className="text-2xl font-bold tracking-tight text-slate-900"
        >
          Stirling PDF Enterprise Platform — Batch 9 (R43-F41 to R43-F45)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Irreversible Stream+Raster
          Redaction, Legal Bates Stamping &amp; Slip-Sheets, Browser WASM+OPFS
          Zero-Upload Mode, R34 Neural PII-to-Redaction Bridge, and
          VeraPDF-Certified PDF/A-1/2b/3b/4.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label
            htmlFor="b9-tenant-id"
            className="block text-xs font-semibold text-slate-700"
          >
            X-Tenant-Id
          </label>
          <input
            id="b9-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField("tenantId", e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label
            htmlFor="b9-bearer-token"
            className="block text-xs font-semibold text-slate-700"
          >
            Authorization Bearer Token
          </label>
          <input
            id="b9-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField("bearerToken", e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 9 feature panels">
        <div
          role="tablist"
          aria-label="Batch 9 features"
          className="flex flex-wrap gap-2 border-b border-slate-200 pb-3"
        >
          {TABS.map((tab) => {
            const isSelected = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                id={`tab-${tab.id}`}
                role="tab"
                type="button"
                aria-selected={isSelected}
                aria-controls={`tabpanel-${tab.id}`}
                onClick={() => navigate("/platform/batch9/" + tab.id)}
                className={`rounded-lg px-3.5 py-2 text-sm font-medium transition-colors ${
                  isSelected
                    ? "bg-indigo-600 text-white shadow-sm"
                    : "border border-slate-200 bg-white text-slate-700 hover:bg-slate-50"
                }`}
              >
                <span className="mr-1.5 font-mono text-xs opacity-80">
                  {tab.code}
                </span>
                {tab.label}
              </button>
            );
          })}
        </div>
      </nav>

      <div
        id={`tabpanel-${activeTab}`}
        role="tabpanel"
        aria-labelledby={`tab-${activeTab}`}
      >
        {activeTab === "r41" && <R41StreamRasterRedactPanel auth={auth} />}
        {activeTab === "r42" && <R42BatesStampingPanel auth={auth} />}
        {activeTab === "r43" && <R43WasmOpfsPanel auth={auth} />}
        {activeTab === "r44" && <R44PiiBridgePanel auth={auth} />}
        {activeTab === "r45" && <R45VeraPdfPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch9PlatformPage;
