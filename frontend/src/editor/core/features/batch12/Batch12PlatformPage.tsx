import { useLocation, useNavigate } from "react-router-dom";
import { useState } from "react";
import type { Batch12AuthConfig } from "@editor/features/batch12/batch12Api";
import {
  loadPlatformPanel,
  type PlatformPanelModule,
} from "@editor/features/platform/loadPlatformPanel";

const panelModules = import.meta.glob<
  PlatformPanelModule<{ auth: Batch12AuthConfig }>
>("./*Panel.tsx");
const R56RebacPanel = loadPlatformPanel(
  panelModules,
  "R56RebacPanel",
  "R56RebacPanel",
);
const R57XrefRepairPanel = loadPlatformPanel(
  panelModules,
  "R57XrefRepairPanel",
  "R57XrefRepairPanel",
);
const R58TocBookmarkPanel = loadPlatformPanel(
  panelModules,
  "R58TocBookmarkPanel",
  "R58TocBookmarkPanel",
);
const R59AesPolicyPanel = loadPlatformPanel(
  panelModules,
  "R59AesPolicyPanel",
  "R59AesPolicyPanel",
);
const R60McpServerPanel = loadPlatformPanel(
  panelModules,
  "R60McpServerPanel",
  "R60McpServerPanel",
);

type Batch12TabId = "r56" | "r57" | "r58" | "r59" | "r60";

interface TabSpec {
  id: Batch12TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: "r56", code: "R43-F56", label: "ReBAC Workspace" },
  { id: "r57", code: "R43-F57", label: "XRef Repair" },
  { id: "r58", code: "R43-F58", label: "TOC & Bookmarks" },
  { id: "r59", code: "R43-F59", label: "AES-256 Policy" },
  { id: "r60", code: "R43-F60", label: "MCP Server" },
];

export function Batch12PlatformPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const activeTab =
    TABS.find(
      (tab) => tab.id === location.pathname.split("/").filter(Boolean).at(-1),
    )?.id ?? TABS[0].id;
  const [auth, setAuth] = useState<Batch12AuthConfig>({
    tenantId: "default-tenant",
    bearerToken: "",
  });

  const handleAuthField = (field: keyof Batch12AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch12-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1
          id="batch12-page-title"
          className="text-2xl font-bold tracking-tight text-slate-900"
        >
          Stirling PDF Enterprise Platform — Batch 12 (R43-F56 to R43-F60)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for R22 ReBAC Workspace &amp;
          Audit Trail, Corrupt &amp; Truncated PDF XRef Repair, Header/Footer,
          TOC &amp; Auto-Bookmark, AES-256 Encryption &amp; Policy Unlocker, and
          MCP Server for Agentic PDF Ops.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label
            htmlFor="b12-tenant-id"
            className="block text-xs font-semibold text-slate-700"
          >
            X-Tenant-Id
          </label>
          <input
            id="b12-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField("tenantId", e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label
            htmlFor="b12-bearer-token"
            className="block text-xs font-semibold text-slate-700"
          >
            Authorization Bearer Token
          </label>
          <input
            id="b12-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField("bearerToken", e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 12 feature panels">
        <div
          role="tablist"
          aria-label="Batch 12 features"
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
                onClick={() => navigate("/platform/batch12/" + tab.id)}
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
        {activeTab === "r56" && <R56RebacPanel auth={auth} />}
        {activeTab === "r57" && <R57XrefRepairPanel auth={auth} />}
        {activeTab === "r58" && <R58TocBookmarkPanel auth={auth} />}
        {activeTab === "r59" && <R59AesPolicyPanel auth={auth} />}
        {activeTab === "r60" && <R60McpServerPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch12PlatformPage;
