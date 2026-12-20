import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch8AuthConfig,
  Batch8UiState,
  FederationRecord,
  R37_ENDPOINT,
  federatedSharingApi,
  getUiStateBadgeClasses,
  isBatch8ApiError,
} from './batch8Api';

interface R37FederationPanelProps {
  auth: Batch8AuthConfig;
}

const ACCESS_SCOPE_OPTIONS = ['READ_ONLY', 'ANNOTATE', 'EXPORT', 'FULL_MARKETPLACE'];
const STATUS_OPTIONS = ['PENDING', 'INVITED', 'ACTIVE', 'SUSPENDED', 'DEGRADED', 'REVOKED'];

export default function R37FederationPanel({ auth }: R37FederationPanelProps) {
  const [items, setItems] = useState<FederationRecord[]>([]);
  const [uiState, setUiState] = useState<Batch8UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [targetOrgId, setTargetOrgId] = useState<string>('org-partner-acme');
  const [datasetSlug, setDatasetSlug] = useState<string>('q4-compliance-corpus');
  const [accessScope, setAccessScope] = useState<string>('READ_ONLY');
  const [revenueShareBps, setRevenueShareBps] = useState<string>('500');
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editAccessScope, setEditAccessScope] = useState<string>('READ_ONLY');
  const [editRevenueShareBps, setEditRevenueShareBps] = useState<string>('500');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await federatedSharingApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Federated sharing service responded in degraded mode; showing latest shares.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch8ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load federated sharing listings.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadRecords();
  }, [loadRecords]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const parsedBps = Number.parseInt(revenueShareBps, 10);

    if (!targetOrgId.trim() || !datasetSlug.trim()) {
      setErrorMessage('Target organization ID and dataset slug are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedBps) || parsedBps < 0 || parsedBps > 10000) {
      setErrorMessage('Revenue share (bps) must be an integer between 0 and 10000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await federatedSharingApi.create(auth, {
        targetOrgId: targetOrgId.trim(),
        datasetSlug: datasetSlug.trim(),
        accessScope,
        revenueShareBps: parsedBps,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created federated share "${datasetSlug.trim()}" for org "${targetOrgId.trim()}".`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create federated share.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: FederationRecord) => {
    setEditingId(item.id);
    setEditAccessScope(item.accessScope || 'READ_ONLY');
    setEditRevenueShareBps(String(item.revenueShareBps ?? 0));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: FederationRecord) => {
    const parsedBps = Number.parseInt(editRevenueShareBps, 10);
    if (!Number.isFinite(parsedBps) || parsedBps < 0 || parsedBps > 10000) {
      setErrorMessage('Revenue share (bps) must be an integer between 0 and 10000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await federatedSharingApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        accessScope: editAccessScope,
        revenueShareBps: parsedBps,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated share "${item.datasetSlug}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update federated share.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: FederationRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await federatedSharingApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted federated share "${item.datasetSlug}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete federated share.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r37-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r37-heading" className="text-lg font-semibold text-slate-900">
            R43-F37 — Cross-Org Federated Sharing &amp; Data Marketplace
          </h2>
          <p className="font-mono text-xs text-slate-500">{R37_ENDPOINT}</p>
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
            onClick={() => void loadRecords()}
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
        aria-label="Create federated sharing agreement"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r37-target-org-id" className="block text-xs font-semibold text-slate-700">
            Target Org ID
          </label>
          <input
            id="r37-target-org-id"
            type="text"
            required
            value={targetOrgId}
            onChange={(e) => setTargetOrgId(e.target.value)}
            placeholder="org-partner-acme"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r37-dataset-slug" className="block text-xs font-semibold text-slate-700">
            Dataset Slug
          </label>
          <input
            id="r37-dataset-slug"
            type="text"
            required
            value={datasetSlug}
            onChange={(e) => setDatasetSlug(e.target.value)}
            placeholder="q4-compliance-corpus"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r37-access-scope" className="block text-xs font-semibold text-slate-700">
            Access Scope
          </label>
          <select
            id="r37-access-scope"
            value={accessScope}
            onChange={(e) => setAccessScope(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {ACCESS_SCOPE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label
            htmlFor="r37-revenue-share-bps"
            className="block text-xs font-semibold text-slate-700"
          >
            Revenue Share (bps, 0–10000)
          </label>
          <input
            id="r37-revenue-share-bps"
            type="number"
            min={0}
            max={10000}
            required
            value={revenueShareBps}
            onChange={(e) => setRevenueShareBps(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r37-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r37-status"
            value={status}
            onChange={(e) => setStatus(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {STATUS_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Share'}
          </button>
        </div>
      </form>

      <div aria-label="Federated sharing agreements list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading federated sharing agreements...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No federated sharing agreements created yet. Use the form above to publish a dataset.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Dataset Slug</th>
                  <th scope="col" className="px-4 py-3">Target Org</th>
                  <th scope="col" className="px-4 py-3">Access Scope</th>
                  <th scope="col" className="px-4 py-3">Revenue Share</th>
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
                        <div>{item.datasetSlug}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.targetOrgId}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r37-edit-scope-${item.id}`} className="sr-only">
                              Access scope
                            </label>
                            <select
                              id={`r37-edit-scope-${item.id}`}
                              value={editAccessScope}
                              onChange={(e) => setEditAccessScope(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {ACCESS_SCOPE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="inline-block rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                            {item.accessScope}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r37-edit-bps-${item.id}`} className="sr-only">
                              Revenue share bps
                            </label>
                            <input
                              id={`r37-edit-bps-${item.id}`}
                              type="number"
                              min={0}
                              max={10000}
                              value={editRevenueShareBps}
                              onChange={(e) => setEditRevenueShareBps(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.revenueShareBps} bps ({(item.revenueShareBps / 100).toFixed(2)}%)
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r37-edit-status-${item.id}`} className="sr-only">
                              Share status
                            </label>
                            <select
                              id={`r37-edit-status-${item.id}`}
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
                          </>
                        ) : (
                          <div>
                            <span className="font-semibold text-slate-800">{item.status}</span>
                            <span className="ml-2 font-mono text-xs text-slate-500">
                              v{item.version ?? 0}
                            </span>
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
