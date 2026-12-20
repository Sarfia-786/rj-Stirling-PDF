import React from 'react';
import { useState } from 'react';
import type { Batch4AuthConfig } from './batch4Api';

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
const R16SdkGrantsPanel = _lazyPanel('R16SdkGrantsPanel', 'R16SdkGrantsPanel');
const R17StoragePartitionsPanel = _lazyPanel('R17StoragePartitionsPanel', 'R17StoragePartitionsPanel');
const R18E2eeVaultPanel = _lazyPanel('R18E2eeVaultPanel', 'R18E2eeVaultPanel');
const R19OnboardingPanel = _lazyPanel('R19OnboardingPanel', 'R19OnboardingPanel');
const R20BillingPanel = _lazyPanel('R20BillingPanel', 'R20BillingPanel');

type Batch4TabId = 'r16' | 'r17' | 'r18' | 'r19' | 'r20';

interface TabDefinition {
  id: Batch4TabId;
  code: string;
  label: string;
}

const TABS: TabDefinition[] = [
  { id: 'r16', code: 'R43-F16', label: 'SDK Grants' },
  { id: 'r17', code: 'R43-F17', label: 'Storage & Backup' },
  { id: 'r18', code: 'R43-F18', label: 'E2EE Vault' },
  { id: 'r19', code: 'R43-F19', label: 'Importer & Templates' },
  { id: 'r20', code: 'R43-F20', label: 'Metering & Billing' },
];

export default function Batch4PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch4TabId>('r16');
  const [auth, setAuth] = useState<Batch4AuthConfig>({
    tenantId: 'default',
    bearerToken: '',
    apiKey: '',
  });

  const authModeLabel = auth.bearerToken.trim()
    ? 'Bearer Token'
    : auth.apiKey.trim()
      ? 'X-API-Key'
      : 'Unauthenticated';

  return (
    <div className="mx-auto max-w-6xl space-y-6 p-4 md:p-6">
      <header className="rounded-xl border border-slate-200 bg-slate-900 p-6 text-white shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div>
            <p className="text-xs font-semibold uppercase tracking-wider text-indigo-300">
              Stirling PDF Enterprise Platform · Batch 4
            </p>
            <h1 className="mt-1 text-2xl font-bold tracking-tight">
              Platform Infrastructure, E2EE Vault &amp; Self-Serve Billing
            </h1>
          </div>
          <span
            role="status"
            aria-live="polite"
            className="rounded-full border border-indigo-400/40 bg-indigo-500/20 px-3 py-1 text-xs font-medium text-indigo-100"
          >
            Auth: {authModeLabel} · Tenant: {auth.tenantId.trim() || 'default'}
          </span>
        </div>

        <form
          aria-label="Batch 4 authentication configuration"
          onSubmit={(e) => e.preventDefault()}
          className="mt-5 grid grid-cols-1 gap-3 rounded-lg border border-slate-700 bg-slate-800/70 p-4 md:grid-cols-3"
        >
          <div>
            <label htmlFor="b4-tenant-id" className="block text-xs font-medium text-slate-300">
              X-Tenant-Id
            </label>
            <input
              id="b4-tenant-id"
              type="text"
              value={auth.tenantId}
              onChange={(e) => setAuth((prev) => ({ ...prev, tenantId: e.target.value }))}
              placeholder="default"
              className="mt-1 w-full rounded-md border border-slate-600 bg-slate-900 px-3 py-1.5 text-sm text-white placeholder-slate-400 focus:border-indigo-400 focus:outline-none"
            />
          </div>

          <div>
            <label htmlFor="b4-bearer-token" className="block text-xs font-medium text-slate-300">
              Authorization Bearer Token
            </label>
            <input
              id="b4-bearer-token"
              type="password"
              autoComplete="off"
              value={auth.bearerToken}
              onChange={(e) => setAuth((prev) => ({ ...prev, bearerToken: e.target.value }))}
              placeholder="Paste JWT / Bearer token"
              className="mt-1 w-full rounded-md border border-slate-600 bg-slate-900 px-3 py-1.5 text-sm text-white placeholder-slate-400 focus:border-indigo-400 focus:outline-none"
            />
          </div>

          <div>
            <label htmlFor="b4-api-key" className="block text-xs font-medium text-slate-300">
              X-API-Key
            </label>
            <input
              id="b4-api-key"
              type="password"
              autoComplete="off"
              value={auth.apiKey}
              onChange={(e) => setAuth((prev) => ({ ...prev, apiKey: e.target.value }))}
              placeholder="Paste tenant API key"
              className="mt-1 w-full rounded-md border border-slate-600 bg-slate-900 px-3 py-1.5 text-sm text-white placeholder-slate-400 focus:border-indigo-400 focus:outline-none"
            />
          </div>
        </form>
      </header>

      <nav aria-label="Batch 4 feature modules">
        <div
          role="tablist"
          aria-label="Batch 4 platform panels"
          className="flex flex-wrap gap-2 border-b border-slate-200 pb-2"
        >
          {TABS.map((tab) => {
            const isSelected = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                id={`tab-${tab.id}`}
                type="button"
                role="tab"
                aria-selected={isSelected}
                aria-controls={`panel-${tab.id}`}
                onClick={() => setActiveTab(tab.id)}
                className={`rounded-lg px-3.5 py-2 text-sm font-medium transition-colors ${
                  isSelected
                    ? 'bg-indigo-600 text-white shadow-sm'
                    : 'bg-slate-100 text-slate-700 hover:bg-slate-200'
                }`}
              >
                <span className="mr-1.5 text-xs opacity-80">{tab.code}</span>
                {tab.label}
              </button>
            );
          })}
        </div>
      </nav>

      <main
        id={`panel-${activeTab}`}
        role="tabpanel"
        aria-labelledby={`tab-${activeTab}`}
      >
        {activeTab === 'r16' && <R16SdkGrantsPanel auth={auth} />}
        {activeTab === 'r17' && <R17StoragePartitionsPanel auth={auth} />}
        {activeTab === 'r18' && <R18E2eeVaultPanel auth={auth} />}
        {activeTab === 'r19' && <R19OnboardingPanel auth={auth} />}
        {activeTab === 'r20' && <R20BillingPanel auth={auth} />}
      </main>
    </div>
  );
}
