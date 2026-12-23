import { useLocation, useNavigate } from "react-router-dom";
import { useState } from "react";
import type { Batch11AuthConfig } from "@editor/features/batch11/batch11Api";
import {
  loadPlatformPanel,
  type PlatformPanelModule,
} from "@editor/features/platform/loadPlatformPanel";

const panelModules = import.meta.glob<
  PlatformPanelModule<{ auth: Batch11AuthConfig }>
>("./*Panel.tsx");
const R51PdfDiffPanel = loadPlatformPanel(
  panelModules,
  "R51PdfDiffPanel",
  "R51PdfDiffPanel",
);
const R52WatchDaemonPanel = loadPlatformPanel(
  panelModules,
  "R52WatchDaemonPanel",
  "R52WatchDaemonPanel",
);
const R53MetaScrubPanel = loadPlatformPanel(
  panelModules,
  "R53MetaScrubPanel",
  "R53MetaScrubPanel",
);
const R54PreflightPanel = loadPlatformPanel(
  panelModules,
  "R54PreflightPanel",
  "R54PreflightPanel",
);
const R55AcroFormPanel = loadPlatformPanel(
  panelModules,
  "R55AcroFormPanel",
  "R55AcroFormPanel",
);

type Batch11TabId = "r51" | "r52" | "r53" | "r54" | "r55";

interface TabSpec {
  id: Batch11TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: "r51", code: "R43-F51", label: "PDF Diff Comparator" },
  { id: "r52", code: "R43-F52", label: "Watch Daemon" },
  { id: "r53", code: "R43-F53", label: "Metadata Scrub" },
  { id: "r54", code: "R43-F54", label: "Print Preflight" },
  { id: "r55", code: "R43-F55", label: "AcroForm Builder" },
];

export function Batch11PlatformPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const activeTab =
    TABS.find(
      (tab) => tab.id === location.pathname.split("/").filter(Boolean).at(-1),
    )?.id ?? TABS[0].id;
  const [auth, setAuth] = useState<Batch11AuthConfig>({
    tenantId: "default-tenant",
    bearerToken: "",
  });

  const handleAuthField = (field: keyof Batch11AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch11-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1
          id="batch11-page-title"
          className="text-2xl font-bold tracking-tight text-slate-900"
        >
          Stirling PDF Enterprise Platform — Batch 11 (R43-F51 to R43-F55)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Pixel + Structural PDF
          Diff Comparator, Watched-Folder &amp; S3/R2 Batch Daemon, Metadata,
          XMP, JS &amp; Embedded-File Scrub, Booklet, N-Up, Crop &amp; Print
          Preflight, and Interactive AcroForm Builder &amp; Flatten.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label
            htmlFor="b11-tenant-id"
            className="block text-xs font-semibold text-slate-700"
          >
            X-Tenant-Id
          </label>
          <input
            id="b11-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField("tenantId", e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label
            htmlFor="b11-bearer-token"
            className="block text-xs font-semibold text-slate-700"
          >
            Authorization Bearer Token
          </label>
          <input
            id="b11-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField("bearerToken", e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 11 feature panels">
        <div
          role="tablist"
          aria-label="Batch 11 features"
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
                onClick={() => navigate("/platform/batch11/" + tab.id)}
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
        {activeTab === "r51" && <R51PdfDiffPanel auth={auth} />}
        {activeTab === "r52" && <R52WatchDaemonPanel auth={auth} />}
        {activeTab === "r53" && <R53MetaScrubPanel auth={auth} />}
        {activeTab === "r54" && <R54PreflightPanel auth={auth} />}
        {activeTab === "r55" && <R55AcroFormPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch11PlatformPage;
