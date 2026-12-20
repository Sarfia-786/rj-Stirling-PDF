import React, { useState } from 'react';
import { Batch6AuthConfig } from './batch6Api';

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
const R26EmailEdgePanel = _lazyPanel('R26EmailEdgePanel', 'R26EmailEdgePanel');
const R27SsoScimPanel = _lazyPanel('R27SsoScimPanel', 'R27SsoScimPanel');
const R28LightRagPanel = _lazyPanel('R28LightRagPanel', 'R28LightRagPanel');
const R29VoiceTtsPanel = _lazyPanel('R29VoiceTtsPanel', 'R29VoiceTtsPanel');
const R30OcrIngestionPanel = _lazyPanel('R30OcrIngestionPanel', 'R30OcrIngestionPanel');

type Batch6TabId = 'r26' | 'r27' | 'r28' | 'r29' | 'r30';

interface TabSpec {
  id: Batch6TabId;
  code: string;
  label: string;
}

const TABS: TabSpec[] = [
  { id: 'r26', code: 'R43-F26', label: 'Branded Email Edge' },
  { id: 'r27', code: 'R43-F27', label: 'SSO / SCIM & Audit' },
  { id: 'r28', code: 'R43-F28', label: 'LightRAG Multi-Hop' },
  { id: 'r29', code: 'R43-F29', label: 'Multilingual TTS & Voice' },
  { id: 'r30', code: 'R43-F30', label: 'Neural OCR & Ingestion' },
];

export default function Batch6PlatformPage() {
  const [activeTab, setActiveTab] = useState<Batch6TabId>('r26');
  const [auth, setAuth] = useState<Batch6AuthConfig>({
    tenantId: 'default-tenant',
    bearerToken: '',
    apiKey: '',
  });

  const handleAuthField = (field: keyof Batch6AuthConfig, value: string) => {
    setAuth((prev) => ({ ...prev, [field]: value }));
  };

  return (
    <main
      aria-labelledby="batch6-page-title"
      className="mx-auto max-w-6xl space-y-6 px-4 py-8 text-slate-900"
    >
      <header className="space-y-2">
        <h1 id="batch6-page-title" className="text-2xl font-bold tracking-tight text-slate-900">
          Stirling PDF Enterprise Platform — Batch 6 (R43-F26 to R43-F30)
        </h1>
        <p className="text-sm text-slate-600">
          Authenticated multi-tenant CRUD console for Branded Email Edge, SSO/SCIM Audit, LightRAG
          Enrichment, Multilingual TTS/Voice, and Neural OCR Ingestion.
        </p>
      </header>

      <section
        aria-label="Tenant and API authentication settings"
        className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="b6-tenant-id" className="block text-xs font-semibold text-slate-700">
            X-Tenant-Id
          </label>
          <input
            id="b6-tenant-id"
            type="text"
            value={auth.tenantId}
            onChange={(e) => handleAuthField('tenantId', e.target.value)}
            placeholder="default-tenant"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b6-bearer-token" className="block text-xs font-semibold text-slate-700">
            Authorization Bearer Token
          </label>
          <input
            id="b6-bearer-token"
            type="password"
            autoComplete="off"
            value={auth.bearerToken}
            onChange={(e) => handleAuthField('bearerToken', e.target.value)}
            placeholder="eyJhbGciOi..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="b6-api-key" className="block text-xs font-semibold text-slate-700">
            X-API-Key
          </label>
          <input
            id="b6-api-key"
            type="password"
            autoComplete="off"
            value={auth.apiKey}
            onChange={(e) => handleAuthField('apiKey', e.target.value)}
            placeholder="sk_live_..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>
      </section>

      <nav aria-label="Batch 6 feature panels">
        <div
          role="tablist"
          aria-label="Batch 6 features"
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
        {activeTab === 'r26' && <R26EmailEdgePanel auth={auth} />}
        {activeTab === 'r27' && <R27SsoScimPanel auth={auth} />}
        {activeTab === 'r28' && <R28LightRagPanel auth={auth} />}
        {activeTab === 'r29' && <R29VoiceTtsPanel auth={auth} />}
        {activeTab === 'r30' && <R30OcrIngestionPanel auth={auth} />}
      </div>
    </main>
  );
}
