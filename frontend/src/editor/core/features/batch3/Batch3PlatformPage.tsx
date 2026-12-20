import React from 'react';
import { useState, useCallback, type KeyboardEvent } from 'react';
import type { Batch3AuthConfig } from './batch3Api';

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
const R07TelemetryPanel = _lazyPanel('R07TelemetryPanel', 'R07TelemetryPanel');
const R12McpServerPanel = _lazyPanel('R12McpServerPanel', 'R12McpServerPanel');
const R03CloudEventsPanel = _lazyPanel('R03CloudEventsPanel', 'R03CloudEventsPanel');
const R24HybridSearchPanel = _lazyPanel('R24HybridSearchPanel', 'R24HybridSearchPanel');
const R15CiQualityPanel = _lazyPanel('R15CiQualityPanel', 'R15CiQualityPanel');

type Batch3TabId = 'r07' | 'r12' | 'r03' | 'r24' | 'r15';

interface TabItem {
  id: Batch3TabId;
  code: string;
  label: string;
}

const TABS: TabItem[] = [
  { id: 'r07', code: 'R43-F11', label: 'Telemetry & SLO' },
  { id: 'r12', code: 'R43-F12', label: 'MCP Tool Contracts' },
  { id: 'r03', code: 'R43-F13', label: 'CloudEvents Bridge' },
  { id: 'r24', code: 'R43-F14', label: 'Hybrid Search' },
  { id: 'r15', code: 'R43-F15', label: 'CI Quality Gates' },
];

export default function Batch3PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch3TabId>('r07');
  const [tenantId, setTenantId] = useState('tenant-default');
  const [bearerToken, setBearerToken] = useState('');
  const [apiKey, setApiKey] = useState('');
  const [baseUrl, setBaseUrl] = useState('');

  const auth: Batch3AuthConfig = {
    tenantId,
    bearerToken,
    apiKey,
    baseUrl,
  };

  const handleTabKeyDown = useCallback(
    (event: KeyboardEvent<HTMLButtonElement>, currentIndex: number) => {
      if (event.key === 'ArrowRight') {
        event.preventDefault();
        const next = TABS[(currentIndex + 1) % TABS.length];
        setActiveTab(next.id);
      } else if (event.key === 'ArrowLeft') {
        event.preventDefault();
        const prev = TABS[(currentIndex - 1 + TABS.length) % TABS.length];
        setActiveTab(prev.id);
      } else if (event.key === 'Home') {
        event.preventDefault();
        setActiveTab(TABS[0].id);
      } else if (event.key === 'End') {
        event.preventDefault();
        setActiveTab(TABS[TABS.length - 1].id);
      }
    },
    [],
  );

  const authModeLabel = bearerToken.trim()
    ? 'Bearer Token'
    : apiKey.trim()
      ? 'X-API-Key'
      : 'Unauthenticated (401 expected)';

  return (
    <main className="mx-auto max-w-6xl space-y-6 px-4 py-6 sm:px-6 lg:px-8">
      <header className="rounded-xl border border-slate-200 bg-white p-6 shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h1 className="text-2xl font-bold tracking-tight text-slate-900">
              Stirling PDF Platform · Batch 3 Operations Console
            </h1>
            <p className="mt-1 text-sm text-slate-600">
              Interactive CRUD control plane for Telemetry SLOs, MCP Tool Contracts, CloudEvents Outbox, Hybrid Search, and CI Quality Gates.
            </p>
          </div>
          <span
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-3 py-1 text-xs font-medium ${
              bearerToken.trim() || apiKey.trim()
                ? 'border-emerald-200 bg-emerald-50 text-emerald-800'
                : 'border-amber-200 bg-amber-50 text-amber-800'
            }`}
          >
            Auth: {authModeLabel}
          </span>
        </div>

        <section
          role="region"
          aria-label="Shared API Authentication Configuration"
          className="mt-5 grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-4"
        >
          <div>
            <label htmlFor="batch3-tenant-id" className="block text-xs font-medium text-slate-700">
              X-Tenant-Id
            </label>
            <input
              id="batch3-tenant-id"
              type="text"
              value={tenantId}
              onChange={(e) => setTenantId(e.target.value)}
              placeholder="tenant-default"
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="batch3-bearer-token" className="block text-xs font-medium text-slate-700">
              Authorization Bearer Token
            </label>
            <input
              id="batch3-bearer-token"
              type="password"
              value={bearerToken}
              onChange={(e) => setBearerToken(e.target.value)}
              placeholder="Optional JWT / Bearer token"
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="batch3-api-key" className="block text-xs font-medium text-slate-700">
              X-API-Key
            </label>
            <input
              id="batch3-api-key"
              type="password"
              value={apiKey}
              onChange={(e) => setApiKey(e.target.value)}
              placeholder="Optional tenant API key"
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="batch3-base-url" className="block text-xs font-medium text-slate-700">
              API Base URL (optional)
            </label>
            <input
              id="batch3-base-url"
              type="url"
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              placeholder="Same origin (default)"
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
        </section>
      </header>

      <nav aria-label="Batch 3 Feature Panels" className="border-b border-slate-200">
        <div role="tablist" aria-label="Batch 3 modules" className="flex flex-wrap gap-2">
          {TABS.map((tab, index) => {
            const isSelected = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                id={`tab-${tab.id}`}
                role="tab"
                type="button"
                aria-selected={isSelected}
                aria-controls={`tabpanel-${tab.id}`}
                tabIndex={isSelected ? 0 : -1}
                onClick={() => setActiveTab(tab.id)}
                onKeyDown={(event) => handleTabKeyDown(event, index)}
                className={`rounded-t-lg border-b-2 px-4 py-2.5 text-sm font-medium transition focus:outline-none focus:ring-2 focus:ring-indigo-500 ${
                  isSelected
                    ? 'border-indigo-600 bg-indigo-50/70 text-indigo-700'
                    : 'border-transparent text-slate-600 hover:border-slate-300 hover:text-slate-900'
                }`}
              >
                <span className="mr-1.5 font-mono text-xs opacity-75">{tab.code}</span>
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
        tabIndex={0}
      >
        {activeTab === 'r07' && <R07TelemetryPanel auth={auth} />}
        {activeTab === 'r12' && <R12McpServerPanel auth={auth} />}
        {activeTab === 'r03' && <R03CloudEventsPanel auth={auth} />}
        {activeTab === 'r24' && <R24HybridSearchPanel auth={auth} />}
        {activeTab === 'r15' && <R15CiQualityPanel auth={auth} />}
      </div>
    </main>
  );
}
