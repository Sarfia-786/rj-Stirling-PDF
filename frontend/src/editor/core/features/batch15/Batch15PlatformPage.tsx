import React, { useState } from 'react';
import { Batch15AuthConfig } from './batch15Api';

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
const R71SlideWebPanel = _lazyPanel('R71SlideWebPanel', 'R71SlideWebPanel');
const R72BurstSplitPanel = _lazyPanel('R72BurstSplitPanel', 'R72BurstSplitPanel');
const R73AirgapK8sPanel = _lazyPanel('R73AirgapK8sPanel', 'R73AirgapK8sPanel');
const R74ExtDockPanel = _lazyPanel('R74ExtDockPanel', 'R74ExtDockPanel');
const R75E2eeZipPanel = _lazyPanel('R75E2eeZipPanel', 'R75E2eeZipPanel');

type Batch15TabId = 'r71' | 'r72' | 'r73' | 'r74' | 'r75';

interface TabSpec {
  id: Batch15TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: 'r71', code: 'R43-F71', label: 'Slide & Web Importer' },
  { id: 'r72', code: 'R43-F72', label: 'Burst Splitter' },
  { id: 'r73', code: 'R43-F73', label: 'Air-Gapped K8s' },
  { id: 'r74', code: 'R43-F74', label: 'Extension Quick-Dock' },
  { id: 'r75', code: 'R43-F75', label: 'E2EE Batch Archive' },
];

export function Batch15PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch15TabId>('r71');
  const [auth, setAuth] = useState<Batch15AuthConfig>({
    tenantId: 'default-tenant',
    bearerToken: '',
  });

  const handleAuthField = (field: keyof Batch15AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch15-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1 id="batch15-page-title" className="text-2xl font-bold tracking-tight text-slate-900">
          Stirling PDF Enterprise Platform — Batch 15 (R43-F71 to R43-F75)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for R30/R05 Slide &amp; Web-Asset PDF Importer,
          Automated Invoice/Check Burst Splitter, Sovereign Air-Gapped K8s Helm Suite, Chrome/Edge
          Extension Quick-PDF Dock, and R08 E2EE Encrypted Batch Archive.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="b15-tenant-id" className="block text-xs font-semibold text-slate-700">
            X-Tenant-Id
          </label>
          <input
            id="b15-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField('tenantId', e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b15-bearer-token" className="block text-xs font-semibold text-slate-700">
            Authorization Bearer Token
          </label>
          <input
            id="b15-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField('bearerToken', e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 15 feature panels">
        <div
          role="tablist"
          aria-label="Batch 15 features"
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
        {activeTab === 'r71' && <R71SlideWebPanel auth={auth} />}
        {activeTab === 'r72' && <R72BurstSplitPanel auth={auth} />}
        {activeTab === 'r73' && <R73AirgapK8sPanel auth={auth} />}
        {activeTab === 'r74' && <R74ExtDockPanel auth={auth} />}
        {activeTab === 'r75' && <R75E2eeZipPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch15PlatformPage;
