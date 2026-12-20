import React, { useState } from 'react';
import { Batch10AuthConfig } from './batch10Api';

const _panelModules = import.meta.glob<Record<string, React.ComponentType<any>>>('./*Panel.tsx');
function _lazyPanel(fileName: string, exportName: string) {
  const loader = _panelModules[`./${fileName}.tsx`];
  if (!loader) {
    const MissingPanel: React.FC<any> = () => (
      <div role="status" className="rounded-lg border border-dashed border-slate-300 p-6 text-sm text-slate-600">
        Feature panel <code>{fileName}</code> is isolated on its dedicated feature PR branch and activates automatically once merged.
      </div>
    );
    return MissingPanel;
  }
  return React.lazy(async () => {
    const mod = await loader();
    const Comp = (mod.default ?? mod[exportName]) as React.ComponentType<any>;
    return { default: Comp };
  });
}
const R46VdrStegoPanel = _lazyPanel('R46VdrStegoPanel', 'R46VdrStegoPanel');
const R47LtvPrepPanel = _lazyPanel('R47LtvPrepPanel', 'R47LtvPrepPanel');
const R48PipelineDagPanel = _lazyPanel('R48PipelineDagPanel', 'R48PipelineDagPanel');
const R49IntakeGatePanel = _lazyPanel('R49IntakeGatePanel', 'R49IntakeGatePanel');
const R50DeepCompressionPanel = _lazyPanel('R50DeepCompressionPanel', 'R50DeepCompressionPanel');

type Batch10TabId = 'r46' | 'r47' | 'r48' | 'r49' | 'r50';

interface TabSpec {
  id: Batch10TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: 'r46', code: 'R43-F46', label: 'VDR Watermark & Stego' },
  { id: 'r47', code: 'R43-F47', label: 'LTV Prep' },
  { id: 'r48', code: 'R43-F48', label: 'Pipeline DAG' },
  { id: 'r49', code: 'R43-F49', label: 'Intake & Split Gate' },
  { id: 'r50', code: 'R43-F50', label: 'Deep Compression' },
];

export function Batch10PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch10TabId>('r46');
  const [auth, setAuth] = useState<Batch10AuthConfig>({
    tenantId: 'default-tenant',
    bearerToken: '',
  });

  const handleAuthField = (field: keyof Batch10AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch10-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1 id="batch10-page-title" className="text-2xl font-bold tracking-tight text-slate-900">
          Stirling PDF Enterprise Platform — Batch 10 (R43-F46 to R43-F50)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for R35 Dynamic VDR Watermark &amp; Stego,
          R33 Pre-Sign AcroForm &amp; LTV Prep, Visual PDF Pipeline DAG Builder,
          R01/R34 Intake &amp; Split-Boundary Gate, and Deep Compression MRC + JBIG2/JPEG2K.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="b10-tenant-id" className="block text-xs font-semibold text-slate-700">
            X-Tenant-Id
          </label>
          <input
            id="b10-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField('tenantId', e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b10-bearer-token" className="block text-xs font-semibold text-slate-700">
            Authorization Bearer Token
          </label>
          <input
            id="b10-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField('bearerToken', e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 10 feature panels">
        <div
          role="tablist"
          aria-label="Batch 10 features"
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
                onClick={() => setActiveTab(tab.id)}
                className={`rounded-lg px-3.5 py-2 text-sm font-medium transition-colors ${
                  isSelected
                    ? 'bg-indigo-600 text-white shadow-sm'
                    : 'border border-slate-200 bg-white text-slate-700 hover:bg-slate-50'
                }`}
              >
                <span className="mr-1.5 font-mono text-xs opacity-80">{tab.code}</span>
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
        {activeTab === 'r46' && <R46VdrStegoPanel auth={auth} />}
        {activeTab === 'r47' && <R47LtvPrepPanel auth={auth} />}
        {activeTab === 'r48' && <R48PipelineDagPanel auth={auth} />}
        {activeTab === 'r49' && <R49IntakeGatePanel auth={auth} />}
        {activeTab === 'r50' && <R50DeepCompressionPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch10PlatformPage;
