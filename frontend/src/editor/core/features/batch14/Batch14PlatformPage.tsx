import React, { useState } from 'react';
import { Batch14AuthConfig } from './batch14Api';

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
const R66PageCleanPanel = _lazyPanel('R66PageCleanPanel', 'R66PageCleanPanel');
const R67EmlPackPanel = _lazyPanel('R67EmlPackPanel', 'R67EmlPackPanel');
const R68FontFlatPanel = _lazyPanel('R68FontFlatPanel', 'R68FontFlatPanel');
const R69OcgCadPanel = _lazyPanel('R69OcgCadPanel', 'R69OcgCadPanel');
const R70RamOnlyPanel = _lazyPanel('R70RamOnlyPanel', 'R70RamOnlyPanel');

type Batch14TabId = 'r66' | 'r67' | 'r68' | 'r69' | 'r70';

interface TabSpec {
  id: Batch14TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: 'r66', code: 'R43-F66', label: 'Page Cleaner' },
  { id: 'r67', code: 'R43-F67', label: 'EML Pack' },
  { id: 'r68', code: 'R43-F68', label: 'Font Flattener' },
  { id: 'r69', code: 'R43-F69', label: 'OCG/CAD Layer' },
  { id: 'r70', code: 'R43-F70', label: 'RAM Ephemeral' },
];

export function Batch14PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch14TabId>('r66');
  const [auth, setAuth] = useState<Batch14AuthConfig>({
    tenantId: 'default-tenant',
    bearerToken: '',
  });

  const handleAuthField = (field: keyof Batch14AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch14-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1 id="batch14-page-title" className="text-2xl font-bold tracking-tight text-slate-900">
          Stirling PDF Enterprise Platform — Batch 14 (R43-F66 to R43-F70)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Multi-Page Blank, Skew &amp; Dupe Cleaner,
          Portfolio Attachment &amp; Email EML Pack, Font Subset, Embed &amp; Outline Flattener,
          Vector-to-CAD / Layer (OCG) Manager, and RAM-Only Zero-Disk Ephemeral Mode.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="b14-tenant-id" className="block text-xs font-semibold text-slate-700">
            X-Tenant-Id
          </label>
          <input
            id="b14-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField('tenantId', e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b14-bearer-token" className="block text-xs font-semibold text-slate-700">
            Authorization Bearer Token
          </label>
          <input
            id="b14-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField('bearerToken', e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 14 feature panels">
        <div
          role="tablist"
          aria-label="Batch 14 features"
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
        {activeTab === 'r66' && <R66PageCleanPanel auth={auth} />}
        {activeTab === 'r67' && <R67EmlPackPanel auth={auth} />}
        {activeTab === 'r68' && <R68FontFlatPanel auth={auth} />}
        {activeTab === 'r69' && <R69OcgCadPanel auth={auth} />}
        {activeTab === 'r70' && <R70RamOnlyPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch14PlatformPage;
