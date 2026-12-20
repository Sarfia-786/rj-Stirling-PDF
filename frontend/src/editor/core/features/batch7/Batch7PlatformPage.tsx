import React, { useState } from 'react';
import { Batch7AuthConfig } from './batch7Api';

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
const R31HelmBundlePanel = _lazyPanel('R31HelmBundlePanel', 'R31HelmBundlePanel');
const R32PluginRuntimePanel = _lazyPanel('R32PluginRuntimePanel', 'R32PluginRuntimePanel');
const R33I18nCompliancePanel = _lazyPanel('R33I18nCompliancePanel', 'R33I18nCompliancePanel');
const R34PwaPushPanel = _lazyPanel('R34PwaPushPanel', 'R34PwaPushPanel');
const R35DomainAgentPanel = _lazyPanel('R35DomainAgentPanel', 'R35DomainAgentPanel');

type Batch7TabId = 'r31' | 'r32' | 'r33' | 'r34' | 'r35';

interface TabSpec {
  id: Batch7TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: 'r31', code: 'R43-F31', label: 'Air-Gapped Helm Bundle' },
  { id: 'r32', code: 'R43-F32', label: 'Sandboxed Plugin Runtime' },
  { id: 'r33', code: 'R43-F33', label: 'i18n, RTL & Compliance' },
  { id: 'r34', code: 'R43-F34', label: 'Offline PWA & Push' },
  { id: 'r35', code: 'R43-F35', label: 'Autonomous Domain Agent v2' },
];

export default function Batch7PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch7TabId>('r31');
  const [auth, setAuth] = useState<Batch7AuthConfig>({
    tenantId: 'default-tenant',
    bearerToken: '',
    apiKey: '',
  });

  const handleAuthField = (field: keyof Batch7AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch7-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1 id="batch7-page-title" className="text-2xl font-bold tracking-tight text-slate-900">
          Stirling PDF Enterprise Platform — Batch 7 (R43-F31 to R43-F35)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Air-Gapped Sovereign Docker/Helm Bundles,
          Sandboxed Plugin &amp; Marketplace Hook Runtime, Full i18n/RTL Regional Compliance Packs,
          Offline-First PWA &amp; Push Alerts, and Self-Optimizing Autonomous Domain Agent v2.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="b7-tenant-id" className="block text-xs font-semibold text-slate-700">
            X-Tenant-Id
          </label>
          <input
            id="b7-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField('tenantId', e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b7-bearer-token" className="block text-xs font-semibold text-slate-700">
            Authorization Bearer Token
          </label>
          <input
            id="b7-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField('bearerToken', e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b7-api-key" className="block text-xs font-semibold text-slate-700">
            X-API-Key
          </label>
          <input
            id="b7-api-key"
            type="password"
            autoComplete="off"
            value={auth.apiKey}
            onChange={(e) => handleAuthField('apiKey', e.target.value)}
            placeholder="sk_live_..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 7 feature panels">
        <div
          role="tablist"
          aria-label="Batch 7 features"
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
        {activeTab === 'r31' && <R31HelmBundlePanel auth={auth} />}
        {activeTab === 'r32' && <R32PluginRuntimePanel auth={auth} />}
        {activeTab === 'r33' && <R33I18nCompliancePanel auth={auth} />}
        {activeTab === 'r34' && <R34PwaPushPanel auth={auth} />}
        {activeTab === 'r35' && <R35DomainAgentPanel auth={auth} />}
      </div>
    </main>
  );
}
