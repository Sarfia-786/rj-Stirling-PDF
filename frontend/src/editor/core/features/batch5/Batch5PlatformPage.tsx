import React from 'react';
import { useState, useCallback, type KeyboardEvent } from 'react';
import type { Batch5AuthConfig } from './batch5Api';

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
const R21PerfCachePanel = _lazyPanel('R21PerfCachePanel', 'R21PerfCachePanel');
const R22CrdtCollabPanel = _lazyPanel('R22CrdtCollabPanel', 'R22CrdtCollabPanel');
const R23AnalyticsPanel = _lazyPanel('R23AnalyticsPanel', 'R23AnalyticsPanel');
const R24ExportPanel = _lazyPanel('R24ExportPanel', 'R24ExportPanel');
const R25FeatureFlagsPanel = _lazyPanel('R25FeatureFlagsPanel', 'R25FeatureFlagsPanel');

type Batch5TabId = 'r21' | 'r22' | 'r23' | 'r24' | 'r25';

interface TabDefinition {
  id: Batch5TabId;
  code: string;
  label: string;
  description: string;
}

const TABS: readonly TabDefinition[] = [
  {
    id: 'r21',
    code: 'R43-F21',
    label: 'Edge Cache & Latency',
    description: 'Edge caching, streaming routes & P95 latency SLOs',
  },
  {
    id: 'r22',
    code: 'R43-F22',
    label: 'CRDT Co-Editing',
    description: 'R11 multiplayer CRDT state vectors & presence',
  },
  {
    id: 'r23',
    code: 'R43-F23',
    label: 'Embedded Analytics',
    description: 'R37 executive dashboards & cron refresh policies',
  },
  {
    id: 'r24',
    code: 'R43-F24',
    label: 'Branded PDF Export',
    description: 'R01 deterministic AST-to-PDF branded report exports',
  },
  {
    id: 'r25',
    code: 'R43-F25',
    label: 'Feature Flags SDK',
    description: 'R16 controlled percentage rollouts & variants',
  },
] as const;

export default function Batch5PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch5TabId>('r21');
  const [tenantId, setTenantId] = useState<string>('tenant-default');
  const [bearerToken, setBearerToken] = useState<string>('');
  const [apiKey, setApiKey] = useState<string>('');
  const [appliedAuth, setAppliedAuth] = useState<Batch5AuthConfig>({
    tenantId: 'tenant-default',
    bearerToken: '',
    apiKey: '',
  });

  const handleApplyAuth = useCallback(() => {
    setAppliedAuth({
      tenantId: tenantId.trim() || 'tenant-default',
      bearerToken: bearerToken.trim(),
      apiKey: apiKey.trim(),
    });
  }, [tenantId, bearerToken, apiKey]);

  const handleTabKeyDown = useCallback(
    (e: KeyboardEvent<HTMLButtonElement>, index: number) => {
      if (e.key === 'ArrowRight') {
        e.preventDefault();
        const next = TABS[(index + 1) % TABS.length];
        setActiveTab(next.id);
      } else if (e.key === 'ArrowLeft') {
        e.preventDefault();
        const prev = TABS[(index - 1 + TABS.length) % TABS.length];
        setActiveTab(prev.id);
      } else if (e.key === 'Home') {
        e.preventDefault();
        setActiveTab(TABS[0].id);
      } else if (e.key === 'End') {
        e.preventDefault();
        setActiveTab(TABS[TABS.length - 1].id);
      }
    },
    []
  );

  const authConfigured =
    appliedAuth.bearerToken.length > 0 || appliedAuth.apiKey.length > 0;

  return (
    <main
      aria-labelledby="batch5-platform-title"
      className="mx-auto max-w-7xl space-y-6 p-6 text-slate-900"
    >
      <header className="rounded-xl border border-slate-200 bg-slate-900 p-6 text-white shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div>
            <p className="text-xs font-semibold uppercase tracking-wider text-indigo-300">
              Stirling PDF Production Platform &bull; Batch 5 (R43-F21 &ndash; R43-F25)
            </p>
            <h1 id="batch5-platform-title" className="mt-1 text-2xl font-bold">
              Batch 5 Enterprise Control Plane
            </h1>
          </div>
          <span
            role="status"
            aria-live="polite"
            className={`inline-flex items-center rounded-full px-3 py-1 text-xs font-semibold ${
              authConfigured
                ? 'bg-emerald-500/20 text-emerald-200 ring-1 ring-emerald-400/40'
                : 'bg-amber-500/20 text-amber-200 ring-1 ring-amber-400/40'
            }`}
          >
            {authConfigured
              ? `Authenticated (${appliedAuth.tenantId})`
              : `No Credentials Set (${appliedAuth.tenantId})`}
          </span>
        </div>

        <section
          aria-label="Shared API authentication configuration"
          className="mt-5 grid grid-cols-1 gap-3 rounded-lg bg-slate-800/80 p-4 md:grid-cols-4"
        >
          <div>
            <label htmlFor="b5-tenant-id" className="block text-xs font-medium text-slate-300">
              X-Tenant-Id
            </label>
            <input
              id="b5-tenant-id"
              type="text"
              value={tenantId}
              onChange={(e) => setTenantId(e.target.value)}
              placeholder="tenant-default"
              className="mt-1 w-full rounded-md border border-slate-600 bg-slate-900 px-3 py-1.5 text-sm text-white placeholder-slate-400"
            />
          </div>
          <div>
            <label htmlFor="b5-bearer-token" className="block text-xs font-medium text-slate-300">
              Authorization Bearer Token
            </label>
            <input
              id="b5-bearer-token"
              type="password"
              value={bearerToken}
              onChange={(e) => setBearerToken(e.target.value)}
              placeholder="eyJhbGciOi..."
              autoComplete="off"
              className="mt-1 w-full rounded-md border border-slate-600 bg-slate-900 px-3 py-1.5 text-sm text-white placeholder-slate-400"
            />
          </div>
          <div>
            <label htmlFor="b5-api-key" className="block text-xs font-medium text-slate-300">
              X-API-Key
            </label>
            <input
              id="b5-api-key"
              type="password"
              value={apiKey}
              onChange={(e) => setApiKey(e.target.value)}
              placeholder="sk_live_..."
              autoComplete="off"
              className="mt-1 w-full rounded-md border border-slate-600 bg-slate-900 px-3 py-1.5 text-sm text-white placeholder-slate-400"
            />
          </div>
          <div className="flex items-end">
            <button
              type="button"
              onClick={handleApplyAuth}
              className="w-full rounded-md bg-indigo-500 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-400 focus:outline-none focus:ring-2 focus:ring-indigo-300"
            >
              Apply Auth Context
            </button>
          </div>
        </section>
      </header>

      <nav aria-label="Batch 5 feature panels">
        <div
          role="tablist"
          aria-label="Batch 5 modules"
          className="grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-5"
        >
          {TABS.map((tab, index) => {
            const selected = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                id={`tab-${tab.id}`}
                type="button"
                role="tab"
                aria-selected={selected}
                aria-controls={`panel-${tab.id}`}
                tabIndex={selected ? 0 : -1}
                onClick={() => setActiveTab(tab.id)}
                onKeyDown={(e) => handleTabKeyDown(e, index)}
                className={`rounded-xl border p-3 text-left transition ${
                  selected
                    ? 'border-indigo-600 bg-indigo-50 text-indigo-950 shadow-sm'
                    : 'border-slate-200 bg-white text-slate-700 hover:border-slate-300 hover:bg-slate-50'
                }`}
              >
                <div className="text-xs font-semibold uppercase tracking-wide text-indigo-600">
                  {tab.code}
                </div>
                <div className="mt-0.5 text-sm font-semibold">{tab.label}</div>
                <div className="mt-0.5 text-xs text-slate-500">{tab.description}</div>
              </button>
            );
          })}
        </div>
      </nav>

      <div
        id={`panel-${activeTab}`}
        role="tabpanel"
        aria-labelledby={`tab-${activeTab}`}
        tabIndex={0}
      >
        {activeTab === 'r21' && <R21PerfCachePanel auth={appliedAuth} />}
        {activeTab === 'r22' && <R22CrdtCollabPanel auth={appliedAuth} />}
        {activeTab === 'r23' && <R23AnalyticsPanel auth={appliedAuth} />}
        {activeTab === 'r24' && <R24ExportPanel auth={appliedAuth} />}
        {activeTab === 'r25' && <R25FeatureFlagsPanel auth={appliedAuth} />}
      </div>
    </main>
  );
}
