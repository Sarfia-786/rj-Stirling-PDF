import { useLocation, useNavigate } from "react-router-dom";
import { useState } from "react";
import type { Batch16AuthConfig } from "@editor/features/batch16/batch16Api";
import {
  loadPlatformPanel,
  type PlatformPanelModule,
} from "@editor/features/platform/loadPlatformPanel";

const panelModules = import.meta.glob<
  PlatformPanelModule<{ auth: Batch16AuthConfig }>
>("./*Panel.tsx");
const R76TauriStudioPanel = loadPlatformPanel(
  panelModules,
  "R76TauriStudioPanel",
  "R76TauriStudioPanel",
);
const R77StampQrPanel = loadPlatformPanel(
  panelModules,
  "R77StampQrPanel",
  "R77StampQrPanel",
);
const R78ActionMigPanel = loadPlatformPanel(
  panelModules,
  "R78ActionMigPanel",
  "R78ActionMigPanel",
);
const R79AiWeightsPanel = loadPlatformPanel(
  panelModules,
  "R79AiWeightsPanel",
  "R79AiWeightsPanel",
);
const R80AutoExecPanel = loadPlatformPanel(
  panelModules,
  "R80AutoExecPanel",
  "R80AutoExecPanel",
);

type Batch16TabId = "r76" | "r77" | "r78" | "r79" | "r80";

interface TabSpec {
  id: Batch16TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: "r76", code: "R43-F76", label: "Tauri Desktop Studio" },
  { id: "r77", code: "R43-F77", label: "Stamp, QR & Seal Library" },
  { id: "r78", code: "R43-F78", label: "Action Migrator" },
  { id: "r79", code: "R43-F79", label: "AI Model Research" },
  { id: "r80", code: "R43-F80", label: "Auto NL Execution" },
];

export function Batch16PlatformPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const activeTab =
    TABS.find(
      (tab) => tab.id === location.pathname.split("/").filter(Boolean).at(-1),
    )?.id ?? TABS[0].id;
  const [auth, setAuth] = useState<Batch16AuthConfig>({
    tenantId: "default-tenant",
    bearerToken: "",
  });

  const handleAuthField = (field: keyof Batch16AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch16-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1
          id="batch16-page-title"
          className="text-2xl font-bold tracking-tight text-slate-900"
        >
          Stirling PDF Enterprise Platform — Batch 16 (R43-F76 to R43-F80)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Tauri Desktop Studio
          (Batch + Hotkey), Custom Stamp, QR &amp; Seal Library, One-Click
          Adobe/Foxit Action Migrator, Open-Weight AI Model Research, and
          Autonomous Natural-Language AI Execution.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label
            htmlFor="b16-tenant-id"
            className="block text-xs font-semibold text-slate-700"
          >
            X-Tenant-Id
          </label>
          <input
            id="b16-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField("tenantId", e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label
            htmlFor="b16-bearer-token"
            className="block text-xs font-semibold text-slate-700"
          >
            Authorization Bearer Token
          </label>
          <input
            id="b16-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField("bearerToken", e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 16 feature panels">
        <div
          role="tablist"
          aria-label="Batch 16 features"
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
                onClick={() => navigate("/platform/batch16/" + tab.id)}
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
        {activeTab === "r76" && <R76TauriStudioPanel auth={auth} />}
        {activeTab === "r77" && <R77StampQrPanel auth={auth} />}
        {activeTab === "r78" && <R78ActionMigPanel auth={auth} />}
        {activeTab === "r79" && <R79AiWeightsPanel auth={auth} />}
        {activeTab === "r80" && <R80AutoExecPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch16PlatformPage;
