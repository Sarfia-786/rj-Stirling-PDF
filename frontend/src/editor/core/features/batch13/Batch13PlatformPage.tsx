import { useLocation, useNavigate } from "react-router-dom";
import { useState } from "react";
import type { Batch13AuthConfig } from "@editor/features/batch13/batch13Api";
import {
  loadPlatformPanel,
  type PlatformPanelModule,
} from "@editor/features/platform/loadPlatformPanel";

const panelModules = import.meta.glob<
  PlatformPanelModule<{ auth: Batch13AuthConfig }>
>("./*Panel.tsx");
const R61WebhooksPanel = loadPlatformPanel(
  panelModules,
  "R61WebhooksPanel",
  "R61WebhooksPanel",
);
const R62WcagTagPanel = loadPlatformPanel(
  panelModules,
  "R62WcagTagPanel",
  "R62WcagTagPanel",
);
const R63BinderPanel = loadPlatformPanel(
  panelModules,
  "R63BinderPanel",
  "R63BinderPanel",
);
const R64AsyncGrpcPanel = loadPlatformPanel(
  panelModules,
  "R64AsyncGrpcPanel",
  "R64AsyncGrpcPanel",
);
const R65FinOpsPanel = loadPlatformPanel(
  panelModules,
  "R65FinOpsPanel",
  "R65FinOpsPanel",
);

type Batch13TabId = "r61" | "r62" | "r63" | "r64" | "r65";

interface TabSpec {
  id: Batch13TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: "r61", code: "R43-F61", label: "Webhooks Pipeline" },
  { id: "r62", code: "R43-F62", label: "WCAG Tag Tree" },
  { id: "r63", code: "R43-F63", label: "Closing Binder" },
  { id: "r64", code: "R43-F64", label: "Async gRPC/S3" },
  { id: "r65", code: "R43-F65", label: "FinOps Telemetry" },
];

export function Batch13PlatformPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const activeTab =
    TABS.find(
      (tab) => tab.id === location.pathname.split("/").filter(Boolean).at(-1),
    )?.id ?? TABS[0].id;
  const [auth, setAuth] = useState<Batch13AuthConfig>({
    tenantId: "default-tenant",
    bearerToken: "",
  });

  const handleAuthField = (field: keyof Batch13AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch13-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1
          id="batch13-page-title"
          className="text-2xl font-bold tracking-tight text-slate-900"
        >
          Stirling PDF Enterprise Platform — Batch 13 (R43-F61 to R43-F65)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for R03 CloudEvents &amp;
          Webhook Pipeline, Accessibility Tag Tree Editor (WCAG), Portfolio
          &amp; Closing-Binder Assembler, High-Throughput Async gRPC/S3 API, and
          R07 Usage Metering &amp; FinOps Telemetry.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label
            htmlFor="b13-tenant-id"
            className="block text-xs font-semibold text-slate-700"
          >
            X-Tenant-Id
          </label>
          <input
            id="b13-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField("tenantId", e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label
            htmlFor="b13-bearer-token"
            className="block text-xs font-semibold text-slate-700"
          >
            Authorization Bearer Token
          </label>
          <input
            id="b13-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField("bearerToken", e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 13 feature panels">
        <div
          role="tablist"
          aria-label="Batch 13 features"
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
                onClick={() => navigate("/platform/batch13/" + tab.id)}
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
        {activeTab === "r61" && <R61WebhooksPanel auth={auth} />}
        {activeTab === "r62" && <R62WcagTagPanel auth={auth} />}
        {activeTab === "r63" && <R63BinderPanel auth={auth} />}
        {activeTab === "r64" && <R64AsyncGrpcPanel auth={auth} />}
        {activeTab === "r65" && <R65FinOpsPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch13PlatformPage;
