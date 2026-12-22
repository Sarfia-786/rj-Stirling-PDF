import React, { useCallback, useEffect, useState } from 'react';
import {
  AirgapK8sRecord,
  Batch15AuthConfig,
  Batch15UiState,
  Batch15UsageMetrics,
  R73_ENDPOINT,
  airgapK8sApi,
  getUiStateBadgeClasses,
  isBatch15ApiError,
} from './batch15Api';

interface R73AirgapK8sPanelProps {
  auth: Batch15AuthConfig;
}

const HELM_CHANNEL_OPTIONS = [
  'SOVEREIGN_LTS',
  'AIRGAP_HARDENED',
  'FEDRAMP_MODERATE',
  'CLASSIFICATION_ENCLAVE',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R73AirgapK8sPanel({ auth }: R73AirgapK8sPanelProps) {
  const [items, setItems] = useState<AirgapK8sRecord[]>([]);
  const [usage, setUsage] = useState<Batch15UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch15UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [releaseName, setReleaseName] = useState<string>('stirling-sovereign-prod');
  const [helmChartChannel, setHelmChartChannel] = useState<string>('SOVEREIGN_LTS');
  const [replicaCount, setReplicaCount] = useState<string>('3');
  const [fipsModeEnabled, setFipsModeEnabled] = useState<boolean>(true);
  const [offlineRegistryMirrored, setOfflineRegistryMirrored] = useState<boolean>(true);
  const [enforceNetworkPolicy, setEnforceNetworkPolicy] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editHelmChartChannel, setEditHelmChartChannel] = useState<string>('SOVEREIGN_LTS');
  const [editReplicaCount, setEditReplicaCount] = useState<string>('3');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await airgapK8sApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Air-gapped K8s Helm service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch15ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load air-gapped Helm releases.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await airgapK8sApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      }
    }
  }, [auth]);

  useEffect(() => {
    void loadRecords();
  }, [loadRecords]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const parsedReplicas = Number.parseInt(replicaCount, 10);

    if (!releaseName.trim()) {
      setErrorMessage('Release name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedReplicas) || parsedReplicas < 1 || parsedReplicas > 50) {
      setErrorMessage('Replica count must be between 1 and 50.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await airgapK8sApi.create(auth, {
        releaseName: releaseName.trim(),
        helmChartChannel,
        replicaCount: parsedReplicas,
        fipsModeEnabled,
        offlineRegistryMirrored,
        enforceNetworkPolicy,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created air-gapped Helm release "${releaseName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create air-gapped Helm release.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AirgapK8sRecord) => {
    setEditingId(item.id);
    setEditHelmChartChannel(item.helmChartChannel || 'SOVEREIGN_LTS');
    setEditReplicaCount(String(item.replicaCount ?? 3));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: AirgapK8sRecord) => {
    const parsedReplicas = Number.parseInt(editReplicaCount, 10);
    if (!Number.isFinite(parsedReplicas) || parsedReplicas < 1 || parsedReplicas > 50) {
      setErrorMessage('Replica count must be between 1 and 50.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await airgapK8sApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        helmChartChannel: editHelmChartChannel,
        replicaCount: parsedReplicas,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated Helm release "${item.releaseName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update air-gapped Helm release.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: AirgapK8sRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await airgapK8sApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted Helm release "${item.releaseName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete air-gapped Helm release.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r73-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r73-heading" className="text-lg font-semibold text-slate-900">
            R43-F73 — Sovereign Air-Gapped K8s Helm Suite
          </h2>
          <p className="font-mono text-xs text-slate-500">{R73_ENDPOINT}</p>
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
            onClick={() => void loadUsage()}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50"
          >
            Usage
          </button>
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
          className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800"
        >
          <p className="font-medium">{errorMessage}</p>
          {correlationId && (
            <p className="mt-1 font-mono text-xs text-red-700">
              Correlation ID: {correlationId}
            </p>
          )}
        </div>
      )}

      {statusMessage && (
        <div
          role="status"
          aria-live="polite"
          className="rounded-lg border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800"
        >
          {statusMessage}
        </div>
      )}

      {usage && (
        <div className="rounded-lg border border-slate-200 bg-slate-50 px-4 py-3 text-xs text-slate-700">
          <span className="font-semibold">Usage:</span>{' '}
          Total {usage.totalRecords ?? 0} · Active {usage.activeRecords ?? 0} · Requests/hr{' '}
          {usage.requestsLastHour ?? 0} / {usage.quotaLimit ?? '∞'}
        </div>
      )}

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create sovereign air-gapped Helm release"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r73-release-name" className="block text-xs font-semibold text-slate-700">
            Release Name
          </label>
          <input
            id="r73-release-name"
            type="text"
            required
            value={releaseName}
            onChange={(e) => setReleaseName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r73-helm-channel" className="block text-xs font-semibold text-slate-700">
            Helm Chart Channel
          </label>
          <select
            id="r73-helm-channel"
            value={helmChartChannel}
            onChange={(e) => setHelmChartChannel(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {HELM_CHANNEL_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r73-replica-count" className="block text-xs font-semibold text-slate-700">
            Replica Count
          </label>
          <input
            id="r73-replica-count"
            type="number"
            min={1}
            max={50}
            value={replicaCount}
            onChange={(e) => setReplicaCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r73-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r73-status"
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

        <div className="flex flex-wrap items-center gap-4 pt-4 md:col-span-2">
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={fipsModeEnabled}
              onChange={(e) => setFipsModeEnabled(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            FIPS Mode
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={offlineRegistryMirrored}
              onChange={(e) => setOfflineRegistryMirrored(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Offline Registry Mirrored
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={enforceNetworkPolicy}
              onChange={(e) => setEnforceNetworkPolicy(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Enforce NetworkPolicy
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Helm Release'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Release</th>
              <th className="px-4 py-3">Channel</th>
              <th className="px-4 py-3">Replicas</th>
              <th className="px-4 py-3">Controls</th>
              <th className="px-4 py-3">Status</th>
              <th className="px-4 py-3">Ver</th>
              <th className="px-4 py-3 text-right">Actions</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-200 bg-white">
            {items.length === 0 ? (
              <tr>
                <td colSpan={7} className="px-4 py-8 text-center text-sm text-slate-500">
                  {uiState === 'loading'
                    ? 'Loading air-gapped Helm releases...'
                    : 'No air-gapped Helm releases found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.releaseName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit helm channel for ${item.releaseName}`}
                          value={editHelmChartChannel}
                          onChange={(e) => setEditHelmChartChannel(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {HELM_CHANNEL_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.helmChartChannel
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit replicas for ${item.releaseName}`}
                          type="number"
                          min={1}
                          max={50}
                          value={editReplicaCount}
                          onChange={(e) => setEditReplicaCount(e.target.value)}
                          className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.replicaCount} pods`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.fipsModeEnabled ? 'FIPS' : 'Standard'} ·{' '}
                      {item.offlineRegistryMirrored ? 'Mirrored' : 'Online'} ·{' '}
                      {item.enforceNetworkPolicy ? 'NetPol' : 'OpenNet'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.releaseName}`}
                          value={editStatus}
                          onChange={(e) => setEditStatus(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {STATUS_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        <span className="rounded bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-800">
                          {item.status}
                        </span>
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-500">v{item.version}</td>
                    <td className="px-4 py-3 text-right">
                      <div className="inline-flex gap-2">
                        {isEditing ? (
                          <>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => void handleUpdate(item)}
                              className="rounded bg-indigo-600 px-2.5 py-1 text-xs font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
                            >
                              Save
                            </button>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => setEditingId(null)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                            >
                              Cancel
                            </button>
                          </>
                        ) : (
                          <>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => startEdit(item)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                            >
                              Edit
                            </button>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => void handleDelete(item)}
                              className="rounded border border-red-200 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-50 disabled:opacity-50"
                            >
                              Delete
                            </button>
                          </>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>
    </section>
  );
}
