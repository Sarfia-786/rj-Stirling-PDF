import React, { useState } from 'react';
import { Batch8AuthConfig } from './batch8Api';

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
const R36GeoReplicationPanel = _lazyPanel('R36GeoReplicationPanel', 'R36GeoReplicationPanel');
const R37FederationPanel = _lazyPanel('R37FederationPanel', 'R37FederationPanel');
const R38WebAppPanel = _lazyPanel('R38WebAppPanel', 'R38WebAppPanel');
const R39DesktopAppPanel = _lazyPanel('R39DesktopAppPanel', 'R39DesktopAppPanel');
const R40PlatformIntegrationPanel = _lazyPanel('R40PlatformIntegrationPanel', 'R40PlatformIntegrationPanel');

type Batch8TabId = 'r36' | 'r37' | 'r38' | 'r39' | 'r40';

interface TabSpec {
  id: Batch8TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: 'r36', code: 'R43-F36', label: 'Geo-Replication' },
  { id: 'r37', code: 'R43-F37', label: 'Federated Sharing' },
  { id: 'r38', code: 'R43-F38', label: 'Standalone Web App' },
  { id: 'r39', code: 'R43-F39', label: 'Standalone Desktop App' },
  { id: 'r40', code: 'R43-F40', label: 'Platform Integration' },
];

export function Batch8PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch8TabId>('r36');
  const [auth, setAuth] = useState<Batch8AuthConfig>({
    tenantId: 'default-tenant',
    bearerToken: '',
  });

  const handleAuthField = (field: keyof Batch8AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch8-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1 id="batch8-page-title" className="text-2xl font-bold tracking-tight text-slate-900">
          Stirling PDF Enterprise Platform — Batch 8 (R43-F36 to R43-F40)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Active-Active Multi-Region Geo-Replication,
          Cross-Org Federated Sharing &amp; Data Marketplace, Standalone Web Application,
          Standalone Desktop Application, and Final Platform Integration.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="b8-tenant-id" className="block text-xs font-semibold text-slate-700">
            X-Tenant-Id
          </label>
          <input
            id="b8-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField('tenantId', e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b8-bearer-token" className="block text-xs font-semibold text-slate-700">
            Authorization Bearer Token
          </label>
          <input
            id="b8-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField('bearerToken', e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 8 feature panels">
        <div
          role="tablist"
          aria-label="Batch 8 features"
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
        {activeTab === 'r36' && <R36GeoReplicationPanel auth={auth} />}
        {activeTab === 'r37' && <R37FederationPanel auth={auth} />}
        {activeTab === 'r38' && <R38WebAppPanel auth={auth} />}
        {activeTab === 'r39' && <R39DesktopAppPanel auth={auth} />}
        {activeTab === 'r40' && <R40PlatformIntegrationPanel auth={auth} />}
      </div>
    </main>
  );
}

export default Batch8PlatformPage;
