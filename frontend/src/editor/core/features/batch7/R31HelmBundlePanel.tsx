import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch7AuthConfig,
  Batch7UiState,
  R31_ENDPOINT,
  batch7Fetch,
  extractCollection,
  generateIdempotencyKey,
  getUiStateBadgeClasses,
  isBatch7ApiError,
} from './batch7Api';

export interface HelmBundleRecord {
  id: string;
  releaseName: string;
  chartVersion: string;
  imageDigest: string;
  airGapped: boolean;
  registryMirror: string;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

interface R31HelmBundlePanelProps {
  auth: Batch7AuthConfig;
}

const STATUS_OPTIONS = ['PENDING', 'PACKAGED', 'VERIFIED', 'DEPLOYED', 'DEGRADED', 'ARCHIVED'];

export default function R31HelmBundlePanel({ auth }: R31HelmBundlePanelProps) {
  const [items, setItems] = useState<HelmBundleRecord[]>([]);
  const [uiState, setUiState] = useState<Batch7UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [releaseName, setReleaseName] = useState<string>('stirling-sovereign-prod');
  const [chartVersion, setChartVersion] = useState<string>('2.4.0');
  const [imageDigest, setImageDigest] = useState<string>(
    'sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08',
  );
  const [airGapped, setAirGapped] = useState<boolean>(true);
  const [registryMirror, setRegistryMirror] = useState<string>('registry.internal.local:5000');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStatus, setEditStatus] = useState<string>('DEPLOYED');

  const loadBundles = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await batch7Fetch<unknown>(R31_ENDPOINT, auth, { method: 'GET' });
        const list = extractCollection<HelmBundleRecord>(res.data);
        setItems(list);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Service responded in degraded mode; showing latest available bundles.');
        } else if (list.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch7ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(err instanceof Error ? err.message : 'Failed to load Helm bundles.');
          setUiState('error');
        }
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadBundles();
  }, [loadBundles]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    if (!releaseName.trim() || !chartVersion.trim() || !imageDigest.trim()) {
      setErrorMessage('Release name, chart version, and image digest are required.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<HelmBundleRecord>(R31_ENDPOINT, auth, {
        method: 'POST',
        idempotencyKey: generateIdempotencyKey('r31-create'),
        body: {
          releaseName: releaseName.trim(),
          chartVersion: chartVersion.trim(),
          imageDigest: imageDigest.trim(),
          airGapped,
          registryMirror: registryMirror.trim(),
        },
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created Helm bundle "${releaseName.trim()}".`);
      await loadBundles(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to create Helm bundle.');
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: HelmBundleRecord) => {
    setEditingId(item.id);
    setEditStatus(item.status || 'DEPLOYED');
    setErrorMessage('');
  };

  const handleUpdate = async (item: HelmBundleRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<HelmBundleRecord>(
        `${R31_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'PATCH',
          idempotencyKey: generateIdempotencyKey('r31-patch'),
          body: {
            expectedVersion: item.version ?? 0,
            status: editStatus,
          },
        },
      );
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated bundle "${item.releaseName}" to status ${editStatus}.`);
      await loadBundles(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to update Helm bundle.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: HelmBundleRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<void>(
        `${R31_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'DELETE',
          idempotencyKey: generateIdempotencyKey('r31-del'),
        },
      );
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted Helm bundle "${item.releaseName}".`);
      await loadBundles(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to delete Helm bundle.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r31-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r31-heading" className="text-lg font-semibold text-slate-900">
            R43-F31 — Air-Gapped Sovereign Docker/Helm Bundle
          </h2>
          <p className="text-xs text-slate-500 font-mono">{R31_ENDPOINT}</p>
        </div>
        <div className="flex items-center gap-3">
          <span
            role="status"
            aria-live="polite"
            data-ui-state={uiState}
            className={`inline-flex items-center rounded-full border px-2.5 py-1 text-xs font-semibold uppercase tracking-wide ${getUiStateBadgeClasses(uiState)}`}
          >
            State: {uiState}
          </span>
          <button
            type="button"
            onClick={() => void loadBundles()}
            disabled={uiState === 'loading'}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </div>

      {errorMessage && (
        <div
          role="alert"
          aria-live="assertive"
          className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800"
        >
          <p className="font-medium">{errorMessage}</p>
          {correlationId && (
            <p className="mt-1 font-mono text-xs text-red-700">Correlation ID: {correlationId}</p>
          )}
        </div>
      )}

      {statusMessage && !errorMessage && (
        <div
          role="status"
          aria-live="polite"
          className={`rounded-lg border px-4 py-3 text-sm ${
            uiState === 'degraded'
              ? 'border-amber-300 bg-amber-50 text-amber-900'
              : 'border-emerald-200 bg-emerald-50 text-emerald-900'
          }`}
        >
          <p className="font-medium">{statusMessage}</p>
          {correlationId && (
            <p className="mt-1 font-mono text-xs opacity-80">Correlation ID: {correlationId}</p>
          )}
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Create air-gapped Helm bundle"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r31-release-name" className="block text-xs font-semibold text-slate-700">
            Release Name
          </label>
          <input
            id="r31-release-name"
            type="text"
            required
            value={releaseName}
            onChange={(e) => setReleaseName(e.target.value)}
            placeholder="stirling-sovereign-prod"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r31-chart-version" className="block text-xs font-semibold text-slate-700">
            Chart Version
          </label>
          <input
            id="r31-chart-version"
            type="text"
            required
            value={chartVersion}
            onChange={(e) => setChartVersion(e.target.value)}
            placeholder="2.4.0"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r31-image-digest" className="block text-xs font-semibold text-slate-700">
            Image Digest
          </label>
          <input
            id="r31-image-digest"
            type="text"
            required
            value={imageDigest}
            onChange={(e) => setImageDigest(e.target.value)}
            placeholder="sha256:..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-xs text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r31-registry-mirror" className="block text-xs font-semibold text-slate-700">
            Registry Mirror
          </label>
          <input
            id="r31-registry-mirror"
            type="text"
            value={registryMirror}
            onChange={(e) => setRegistryMirror(e.target.value)}
            placeholder="registry.internal.local:5000"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-end justify-between gap-4">
          <label htmlFor="r31-air-gapped" className="inline-flex items-center gap-2 text-sm text-slate-700">
            <input
              id="r31-air-gapped"
              type="checkbox"
              checked={airGapped}
              onChange={(e) => setAirGapped(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Air-Gapped Mode
          </label>
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Bundle'}
          </button>
        </div>
      </form>

      <div aria-label="Helm bundles list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading Helm bundles...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No air-gapped Helm bundles registered yet. Use the form above to package a release.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Release</th>
                  <th scope="col" className="px-4 py-3">Chart &amp; Digest</th>
                  <th scope="col" className="px-4 py-3">Mirror / Air-Gapped</th>
                  <th scope="col" className="px-4 py-3">Status &amp; Ver</th>
                  <th scope="col" className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-200 bg-white">
                {items.map((item) => {
                  const isEditing = editingId === item.id;
                  const isBusy = busyId === item.id;
                  return (
                    <tr key={item.id} className="hover:bg-slate-50">
                      <td className="px-4 py-3 font-medium text-slate-900">
                        <div>{item.releaseName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        <div className="text-slate-800">v{item.chartVersion}</div>
                        <div className="max-w-xs truncate font-mono text-xs text-slate-500" title={item.imageDigest}>
                          {item.imageDigest}
                        </div>
                      </td>
                      <td className="px-4 py-3">
                        <div className="text-slate-800">{item.registryMirror || '—'}</div>
                        <span className="inline-block rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                          {item.airGapped ? 'Air-Gapped' : 'Connected'}
                        </span>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <div className="flex items-center gap-2">
                            <label htmlFor={`r31-status-${item.id}`} className="sr-only">
                              Bundle status
                            </label>
                            <select
                              id={`r31-status-${item.id}`}
                              value={editStatus}
                              onChange={(e) => setEditStatus(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {STATUS_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </div>
                        ) : (
                          <div>
                            <span className="font-semibold text-slate-800">{item.status}</span>
                            <span className="ml-2 font-mono text-xs text-slate-500">v{item.version ?? 0}</span>
                          </div>
                        )}
                      </td>
                      <td className="px-4 py-3 text-right">
                        <div className="inline-flex items-center gap-2">
                          {isEditing ? (
                            <>
                              <button
                                type="button"
                                disabled={isBusy}
                                onClick={() => void handleUpdate(item)}
                                className="rounded bg-emerald-600 px-2.5 py-1 text-xs font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
                              >
                                {isBusy ? 'Saving...' : 'Save'}
                              </button>
                              <button
                                type="button"
                                disabled={isBusy}
                                onClick={() => setEditingId(null)}
                                className="rounded border border-slate-300 bg-white px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                              >
                                Cancel
                              </button>
                            </>
                          ) : (
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => startEdit(item)}
                              className="rounded border border-indigo-300 bg-indigo-50 px-2.5 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100 disabled:opacity-50"
                            >
                              Edit
                            </button>
                          )}
                          <button
                            type="button"
                            disabled={isBusy}
                            onClick={() => void handleDelete(item)}
                            className="rounded border border-red-300 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                          >
                            Delete
                          </button>
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </section>
  );
}
