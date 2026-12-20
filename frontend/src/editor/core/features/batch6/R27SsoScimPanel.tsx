import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch6AuthConfig,
  Batch6UiState,
  batch6Fetch,
  extractCollection,
  getUiStateBadgeClasses,
  isBatch6ApiError,
} from './batch6Api';

const BASE_URL = '/api/v2/rj_stirling_pdf/sso-saml-oidc-scim-immutable-audit-log';

export interface SsoScimRecord {
  id: string;
  version?: number;
  providerType: string;
  issuerUrl: string;
  clientId: string;
  scimEnabled: boolean;
  status: string;
  createdAt?: string;
  updatedAt?: string;
}

interface R27SsoScimPanelProps {
  auth: Batch6AuthConfig;
}

const PROVIDER_TYPES = ['SAML2', 'OIDC', 'OKTA_SAML', 'ENTRA_OIDC', 'GOOGLE_OIDC'];
const STATUS_OPTIONS = ['ACTIVE', 'PENDING', 'SUSPENDED', 'REVOKED'];

export default function R27SsoScimPanel({ auth }: R27SsoScimPanelProps) {
  const [records, setRecords] = useState<SsoScimRecord[]>([]);
  const [uiState, setUiState] = useState<Batch6UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading SSO/SCIM configurations...');
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);

  const [providerType, setProviderType] = useState<string>('OIDC');
  const [issuerUrl, setIssuerUrl] = useState<string>('');
  const [clientId, setClientId] = useState<string>('');
  const [scimEnabled, setScimEnabled] = useState<boolean>(true);

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editScimEnabled, setEditScimEnabled] = useState<boolean>(true);
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');
  const [editVersion, setEditVersion] = useState<number>(1);

  const loadRecords = useCallback(async () => {
    setUiState('loading');
    setStatusMessage('Fetching SSO/SCIM & immutable audit configurations...');
    try {
      const res = await batch6Fetch<unknown>(BASE_URL, auth, { method: 'GET' });
      const items = extractCollection<SsoScimRecord>(res.data);
      setRecords(items);
      setLastCorrelationId(res.correlationId);
      if (res.degraded) {
        setUiState('degraded');
        setStatusMessage('Loaded in degraded mode; SCIM sync or audit stream is delayed.');
      } else if (items.length === 0) {
        setUiState('empty');
        setStatusMessage('No SSO/SCIM identity providers configured yet.');
      } else {
        setUiState('active');
        setStatusMessage(`Loaded ${items.length} SSO/SCIM provider record(s).`);
      }
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to load SSO/SCIM configurations.');
      }
    }
  }, [auth]);

  useEffect(() => {
    void loadRecords();
  }, [loadRecords]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage('Registering SSO/SCIM provider...');
    try {
      const res = await batch6Fetch<SsoScimRecord>(BASE_URL, auth, {
        method: 'POST',
        body: {
          providerType,
          issuerUrl: issuerUrl.trim(),
          clientId: clientId.trim(),
          scimEnabled,
        },
      });
      setLastCorrelationId(res.correlationId);
      setIssuerUrl('');
      setClientId('');
      setScimEnabled(true);
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(
        res.degraded
          ? 'Provider registered, but audit pipeline reported degraded status.'
          : 'SSO/SCIM provider registered successfully.',
      );
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to create SSO/SCIM provider.');
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const startEdit = (record: SsoScimRecord) => {
    setEditingId(String(record.id));
    setEditScimEnabled(Boolean(record.scimEnabled));
    setEditStatus(record.status || 'ACTIVE');
    setEditVersion(typeof record.version === 'number' ? record.version : 1);
  };

  const handleUpdate = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Updating SSO/SCIM provider ${id}...`);
    try {
      const res = await batch6Fetch<SsoScimRecord>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: editVersion,
            scimEnabled: editScimEnabled,
            status: editStatus,
          },
        },
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Updated SSO/SCIM provider ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to update SSO/SCIM provider ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleDelete = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Removing SSO/SCIM provider ${id}...`);
    try {
      const res = await batch6Fetch<void>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        { method: 'DELETE' },
      );
      setLastCorrelationId(res.correlationId);
      if (editingId === id) {
        setEditingId(null);
      }
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Deleted SSO/SCIM provider ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to delete SSO/SCIM provider ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <section
      aria-labelledby="r27-heading"
      aria-busy={uiState === 'loading'}
      data-ui-state={uiState}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r27-heading" className="text-lg font-semibold text-slate-900">
            R43-F27: SSO SAML/OIDC, SCIM &amp; Immutable Audit Log
          </h2>
          <p className="text-sm text-slate-600">
            Configure enterprise identity providers, SCIM provisioning, and tamper-evident audit state.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold uppercase tracking-wide ${getUiStateBadgeClasses(uiState)}`}
          >
            {uiState}
          </span>
          <button
            type="button"
            onClick={() => void loadRecords()}
            disabled={uiState === 'loading' || isSubmitting}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </header>

      <div
        role={uiState === 'error' ? 'alert' : 'status'}
        aria-live="polite"
        className={`rounded-lg border px-4 py-3 text-sm ${getUiStateBadgeClasses(uiState)}`}
      >
        <div className="flex flex-wrap items-center justify-between gap-2">
          <span>{statusMessage}</span>
          {lastCorrelationId && (
            <span className="font-mono text-xs opacity-80">
              Correlation: {lastCorrelationId}
            </span>
          )}
        </div>
      </div>

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create SSO and SCIM provider"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r27-provider" className="block text-xs font-semibold text-slate-700">
            Provider Type
          </label>
          <select
            id="r27-provider"
            value={providerType}
            onChange={(e) => setProviderType(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {PROVIDER_TYPES.map((pt) => (
              <option key={pt} value={pt}>
                {pt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r27-client-id" className="block text-xs font-semibold text-slate-700">
            Client ID
          </label>
          <input
            id="r27-client-id"
            type="text"
            required
            value={clientId}
            onChange={(e) => setClientId(e.target.value)}
            placeholder="stirling-enterprise-client"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r27-issuer" className="block text-xs font-semibold text-slate-700">
            Issuer URL
          </label>
          <input
            id="r27-issuer"
            type="url"
            required
            value={issuerUrl}
            onChange={(e) => setIssuerUrl(e.target.value)}
            placeholder="https://idp.example.com/oauth2/default"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-center gap-2">
          <input
            id="r27-scim"
            type="checkbox"
            checked={scimEnabled}
            onChange={(e) => setScimEnabled(e.target.checked)}
            className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
          />
          <label htmlFor="r27-scim" className="text-sm font-medium text-slate-700">
            Enable SCIM 2.0 Directory Provisioning
          </label>
        </div>

        <div className="flex justify-end">
          <button
            type="submit"
            disabled={isSubmitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {isSubmitting ? 'Registering...' : 'Register Identity Provider'}
          </button>
        </div>
      </form>

      <div aria-label="SSO and SCIM providers list" className="overflow-x-auto">
        {records.length === 0 ? (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            {uiState === 'loading'
              ? 'Loading SSO/SCIM configurations...'
              : 'No SSO/SCIM identity providers configured.'}
          </p>
        ) : (
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Provider &amp; Client</th>
                <th scope="col" className="px-3 py-2">Issuer URL</th>
                <th scope="col" className="px-3 py-2">SCIM / Status</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {records.map((rec) => {
                const idStr = String(rec.id);
                const isEditing = editingId === idStr;
                return (
                  <tr key={idStr} className="hover:bg-slate-50">
                    <td className="px-3 py-3 align-top">
                      <div className="font-semibold text-slate-900">{rec.providerType}</div>
                      <div className="font-mono text-xs text-slate-500">{rec.clientId}</div>
                    </td>
                    <td className="px-3 py-3 align-top font-mono text-xs text-slate-700 break-all">
                      {rec.issuerUrl}
                    </td>
                    <td className="px-3 py-3 align-top">
                      {isEditing ? (
                        <div className="flex flex-col gap-2">
                          <label className="flex items-center gap-1.5 text-xs text-slate-700">
                            <input
                              type="checkbox"
                              checked={editScimEnabled}
                              onChange={(e) => setEditScimEnabled(e.target.checked)}
                            />
                            SCIM Enabled
                          </label>
                          <label className="sr-only" htmlFor={`r27-status-${idStr}`}>
                            Provider status
                          </label>
                          <select
                            id={`r27-status-${idStr}`}
                            value={editStatus}
                            onChange={(e) => setEditStatus(e.target.value)}
                            className="rounded border border-slate-300 px-2 py-1 text-xs"
                          >
                            {STATUS_OPTIONS.map((st) => (
                              <option key={st} value={st}>
                                {st}
                              </option>
                            ))}
                          </select>
                          <label className="text-xs text-slate-600">
                            Version:
                            <input
                              type="number"
                              min={0}
                              value={editVersion}
                              onChange={(e) =>
                                setEditVersion(Number.parseInt(e.target.value, 10) || 0)
                              }
                              className="ml-1 w-16 rounded border border-slate-300 px-1.5 py-0.5 text-xs"
                            />
                          </label>
                        </div>
                      ) : (
                        <div className="space-y-1">
                          <span className="inline-flex rounded-full bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-800">
                            {rec.status}
                          </span>
                          <div className="text-xs text-slate-600">
                            SCIM: {rec.scimEnabled ? 'Enabled' : 'Disabled'} · v{rec.version ?? 1}
                          </div>
                        </div>
                      )}
                    </td>
                    <td className="px-3 py-3 align-top text-right">
                      <div className="flex justify-end gap-2">
                        {isEditing ? (
                          <>
                            <button
                              type="button"
                              disabled={isSubmitting}
                              onClick={() => void handleUpdate(idStr)}
                              className="rounded bg-emerald-600 px-2.5 py-1 text-xs font-semibold text-white hover:bg-emerald-700 disabled:opacity-50"
                            >
                              Save
                            </button>
                            <button
                              type="button"
                              onClick={() => setEditingId(null)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100"
                            >
                              Cancel
                            </button>
                          </>
                        ) : (
                          <>
                            <button
                              type="button"
                              onClick={() => startEdit(rec)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100"
                            >
                              Edit
                            </button>
                            <button
                              type="button"
                              disabled={isSubmitting}
                              onClick={() => void handleDelete(idStr)}
                              className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                            >
                              Delete
                            </button>
                          </>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </div>
    </section>
  );
}
