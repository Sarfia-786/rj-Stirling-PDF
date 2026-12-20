import { useState, useEffect, useCallback } from 'react';
import type { FormEvent } from 'react';
import {
  BATCH4_ENDPOINTS,
  batch4Fetch,
  extractList,
  getUiStateBadgeClasses,
  isBatch4ApiError,
} from './batch4Api';
import type { Batch4ApiError, Batch4AuthConfig, Batch4UiState } from './batch4Api';

export interface SdkGrantRecord {
  id: string;
  clientName: string;
  sdkLanguage: string;
  apiVersion: string;
  scopes: string[];
  ttlDays: number;
  status?: string;
  version?: number;
  revokedReason?: string;
  createdAt?: string;
}

interface R16SdkGrantsPanelProps {
  auth: Batch4AuthConfig;
}

export default function R16SdkGrantsPanel({ auth }: R16SdkGrantsPanelProps) {
  const [items, setItems] = useState<SdkGrantRecord[]>([]);
  const [uiState, setUiState] = useState<Batch4UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading SDK grants...');
  const [apiError, setApiError] = useState<Batch4ApiError | null>(null);
  const [busy, setBusy] = useState<boolean>(false);

  // Create form state
  const [clientName, setClientName] = useState<string>('');
  const [sdkLanguage, setSdkLanguage] = useState<string>('typescript');
  const [apiVersion, setApiVersion] = useState<string>('v1.0');
  const [scopesInput, setScopesInput] = useState<string>('pdf:read,pdf:transform');
  const [ttlDays, setTtlDays] = useState<string>('30');

  // Revoke (PATCH) state
  const [selectedRevokeId, setSelectedRevokeId] = useState<string | null>(null);
  const [revokeReason, setRevokeReason] = useState<string>('Key rotation');
  const [revokeVersion, setRevokeVersion] = useState<string>('1');

  const loadGrants = useCallback(
    async (preserveSuccessMessage?: string) => {
      setBusy(true);
      setUiState('loading');
      setApiError(null);
      try {
        const res = await batch4Fetch<unknown>(BATCH4_ENDPOINTS.r16SdkGrants, auth, {
          method: 'GET',
        });
        const list = extractList<SdkGrantRecord>(res.data);
        setItems(list);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Service responded in degraded mode. Some grant metadata may be delayed.');
        } else if (preserveSuccessMessage) {
          setUiState('success');
          setStatusMessage(preserveSuccessMessage);
        } else if (list.length === 0) {
          setUiState('empty');
          setStatusMessage('No typed SDK grants found for this tenant.');
        } else {
          setUiState('active');
          setStatusMessage(`Loaded ${list.length} SDK grant${list.length === 1 ? '' : 's'}.`);
        }
      } catch (err) {
        if (isBatch4ApiError(err)) {
          setApiError(err);
          setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
          setStatusMessage(err.message);
        } else {
          setUiState('error');
          setStatusMessage('Failed to load SDK grants.');
        }
      } finally {
        setBusy(false);
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadGrants();
  }, [loadGrants]);

  const handleCreate = async (e: FormEvent) => {
    e.preventDefault();
    if (!clientName.trim()) {
      setUiState('error');
      setStatusMessage('Client name is required.');
      return;
    }
    setBusy(true);
    setApiError(null);
    const scopes = scopesInput
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const parsedTtl = Math.max(1, Number.parseInt(ttlDays, 10) || 30);

    try {
      const res = await batch4Fetch<SdkGrantRecord>(BATCH4_ENDPOINTS.r16SdkGrants, auth, {
        method: 'POST',
        body: {
          clientName: clientName.trim(),
          sdkLanguage: sdkLanguage.trim(),
          apiVersion: apiVersion.trim(),
          scopes,
          ttlDays: parsedTtl,
        },
      });
      setClientName('');
      if (res.degraded) {
        setUiState('degraded');
        setStatusMessage('Grant created in degraded mode.');
      }
      await loadGrants(`Created SDK grant for "${clientName.trim()}".`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to create SDK grant.');
      }
      setBusy(false);
    }
  };

  const openRevokeForm = (record: SdkGrantRecord) => {
    setSelectedRevokeId(record.id);
    setRevokeVersion(String(record.version ?? 1));
    setRevokeReason('Scheduled credential revocation');
  };

  const handleRevoke = async (e: FormEvent) => {
    e.preventDefault();
    if (!selectedRevokeId) return;
    setBusy(true);
    setApiError(null);
    const expectedVersion = Number.parseInt(revokeVersion, 10) || 1;
    try {
      await batch4Fetch<SdkGrantRecord>(
        `${BATCH4_ENDPOINTS.r16SdkGrants}/${encodeURIComponent(selectedRevokeId)}/revoke`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion,
            reason: revokeReason.trim() || 'Revoked by administrator',
          },
        },
      );
      const revokedId = selectedRevokeId;
      setSelectedRevokeId(null);
      await loadGrants(`Revoked SDK grant ${revokedId}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to revoke SDK grant.');
      }
      setBusy(false);
    }
  };

  const handleDelete = async (id: string) => {
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<void>(`${BATCH4_ENDPOINTS.r16SdkGrants}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      if (selectedRevokeId === id) {
        setSelectedRevokeId(null);
      }
      await loadGrants(`Deleted SDK grant ${id}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to delete SDK grant.');
      }
      setBusy(false);
    }
  };

  return (
    <section
      aria-labelledby="r16-heading"
      aria-busy={busy}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r16-heading" className="text-lg font-semibold text-slate-900">
            R43-F16: Frozen v1.0 OpenAPI/gRPC &amp; Typed SDK Grants
          </h2>
          <p className="text-sm text-slate-600">
            Issue, revoke, and manage version-locked client SDK grants.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            role="status"
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-medium uppercase tracking-wide ${getUiStateBadgeClasses(uiState)}`}
          >
            {uiState}
          </span>
          <button
            type="button"
            onClick={() => void loadGrants()}
            disabled={busy}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </div>

      {uiState === 'error' || uiState === 'degraded' ? (
        <div
          role="alert"
          className={`rounded-lg border p-3 text-sm ${
            uiState === 'degraded'
              ? 'border-amber-300 bg-amber-50 text-amber-900'
              : 'border-red-200 bg-red-50 text-red-800'
          }`}
        >
          <p className="font-medium">{statusMessage}</p>
          {apiError && (
            <p className="mt-1 text-xs opacity-80">
              HTTP {apiError.status} ({apiError.code}) · Correlation ID: {apiError.correlationId}
            </p>
          )}
        </div>
      ) : (
        <div role="status" aria-live="polite" className="text-xs text-slate-600">
          {statusMessage}
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Create SDK grant"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-5"
      >
        <div>
          <label htmlFor="r16-client-name" className="block text-xs font-medium text-slate-700">
            Client Name
          </label>
          <input
            id="r16-client-name"
            type="text"
            required
            value={clientName}
            onChange={(e) => setClientName(e.target.value)}
            placeholder="acme-pdf-worker"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r16-sdk-lang" className="block text-xs font-medium text-slate-700">
            SDK Language
          </label>
          <select
            id="r16-sdk-lang"
            value={sdkLanguage}
            onChange={(e) => setSdkLanguage(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            <option value="typescript">TypeScript</option>
            <option value="java">Java</option>
            <option value="python">Python</option>
            <option value="go">Go</option>
            <option value="rust">Rust</option>
          </select>
        </div>

        <div>
          <label htmlFor="r16-api-version" className="block text-xs font-medium text-slate-700">
            API Version
          </label>
          <input
            id="r16-api-version"
            type="text"
            required
            value={apiVersion}
            onChange={(e) => setApiVersion(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r16-scopes" className="block text-xs font-medium text-slate-700">
            Scopes (comma-separated)
          </label>
          <input
            id="r16-scopes"
            type="text"
            value={scopesInput}
            onChange={(e) => setScopesInput(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-end gap-2">
          <div className="flex-1">
            <label htmlFor="r16-ttl" className="block text-xs font-medium text-slate-700">
              TTL (Days)
            </label>
            <input
              id="r16-ttl"
              type="number"
              min={1}
              max={365}
              value={ttlDays}
              onChange={(e) => setTtlDays(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
            />
          </div>
          <button
            type="submit"
            disabled={busy}
            className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            Create Grant
          </button>
        </div>
      </form>

      {selectedRevokeId && (
        <form
          onSubmit={handleRevoke}
          aria-label="Revoke SDK grant"
          className="grid grid-cols-1 gap-3 rounded-lg border border-amber-200 bg-amber-50 p-4 md:grid-cols-4"
        >
          <div className="md:col-span-2">
            <label htmlFor="r16-revoke-reason" className="block text-xs font-medium text-amber-900">
              Revoke Reason (Grant {selectedRevokeId})
            </label>
            <input
              id="r16-revoke-reason"
              type="text"
              required
              value={revokeReason}
              onChange={(e) => setRevokeReason(e.target.value)}
              className="mt-1 w-full rounded-md border border-amber-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="r16-revoke-ver" className="block text-xs font-medium text-amber-900">
              Expected Version
            </label>
            <input
              id="r16-revoke-ver"
              type="number"
              min={1}
              required
              value={revokeVersion}
              onChange={(e) => setRevokeVersion(e.target.value)}
              className="mt-1 w-full rounded-md border border-amber-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div className="flex items-end gap-2">
            <button
              type="submit"
              disabled={busy}
              className="rounded-md bg-amber-700 px-3 py-1.5 text-sm font-medium text-white hover:bg-amber-800 disabled:opacity-50"
            >
              Confirm Revoke
            </button>
            <button
              type="button"
              onClick={() => setSelectedRevokeId(null)}
              className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-700 hover:bg-slate-50"
            >
              Cancel
            </button>
          </div>
        </form>
      )}

      {uiState === 'loading' && items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading typed SDK grants...
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No SDK grants configured yet. Use the form above to issue a frozen v1.0 grant.
        </div>
      ) : (
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Client</th>
                <th scope="col" className="px-3 py-2">SDK / Version</th>
                <th scope="col" className="px-3 py-2">Scopes</th>
                <th scope="col" className="px-3 py-2">TTL</th>
                <th scope="col" className="px-3 py-2">Status / Ver</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {items.map((item) => (
                <tr key={item.id}>
                  <td className="px-3 py-2 font-medium text-slate-900">
                    {item.clientName}
                    <div className="text-xs font-normal text-slate-500">{item.id}</div>
                  </td>
                  <td className="px-3 py-2 text-slate-700">
                    {item.sdkLanguage} · {item.apiVersion}
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-600">
                    {Array.isArray(item.scopes) ? item.scopes.join(', ') : String(item.scopes ?? '')}
                  </td>
                  <td className="px-3 py-2 text-slate-700">{item.ttlDays}d</td>
                  <td className="px-3 py-2 text-xs text-slate-700">
                    <span className="font-medium">{item.status ?? 'ACTIVE'}</span> (v{item.version ?? 1})
                  </td>
                  <td className="px-3 py-2 text-right">
                    <div className="inline-flex gap-2">
                      <button
                        type="button"
                        onClick={() => openRevokeForm(item)}
                        disabled={busy}
                        className="rounded border border-amber-300 bg-amber-50 px-2 py-1 text-xs font-medium text-amber-800 hover:bg-amber-100 disabled:opacity-50"
                      >
                        Revoke
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleDelete(item.id)}
                        disabled={busy}
                        className="rounded border border-red-200 bg-red-50 px-2 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                      >
                        Delete
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
