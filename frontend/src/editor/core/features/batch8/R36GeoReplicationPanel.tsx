import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch8AuthConfig,
  Batch8UiState,
  GeoReplicationRecord,
  R36_ENDPOINT,
  geoReplicationApi,
  getUiStateBadgeClasses,
  isBatch8ApiError,
} from './batch8Api';

interface R36GeoReplicationPanelProps {
  auth: Batch8AuthConfig;
}

const CONFLICT_RESOLUTION_OPTIONS = ['LWW', 'CRDT', 'MANUAL', 'PRIMARY_WINS'];
const STATUS_OPTIONS = ['PENDING', 'SYNCING', 'ACTIVE', 'DEGRADED', 'PAUSED', 'ARCHIVED'];

function parseRegions(raw: string): string[] {
  return raw
    .split(',')
    .map((r) => r.trim())
    .filter(Boolean);
}

export default function R36GeoReplicationPanel({ auth }: R36GeoReplicationPanelProps) {
  const [items, setItems] = useState<GeoReplicationRecord[]>([]);
  const [uiState, setUiState] = useState<Batch8UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [primaryRegion, setPrimaryRegion] = useState<string>('us-east-1');
  const [replicaRegionsText, setReplicaRegionsText] = useState<string>('eu-central-1, ap-south-1');
  const [conflictResolution, setConflictResolution] = useState<string>('CRDT');
  const [rpoSeconds, setRpoSeconds] = useState<string>('15');
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editConflictResolution, setEditConflictResolution] = useState<string>('CRDT');
  const [editRpoSeconds, setEditRpoSeconds] = useState<string>('15');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await geoReplicationApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Geo-replication service responded in degraded mode; showing latest cached topologies.',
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
            err instanceof Error ? err.message : 'Failed to load geo-replication topologies.',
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
    const replicaRegions = parseRegions(replicaRegionsText);
    const parsedRpo = Number.parseInt(rpoSeconds, 10);

    if (!primaryRegion.trim() || replicaRegions.length === 0) {
      setErrorMessage('Primary region and at least one replica region are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedRpo) || parsedRpo < 0) {
      setErrorMessage('RPO seconds must be a non-negative integer.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await geoReplicationApi.create(auth, {
        primaryRegion: primaryRegion.trim(),
        replicaRegions,
        conflictResolution,
        rpoSeconds: parsedRpo,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created geo-replication topology for primary region "${primaryRegion.trim()}".`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create geo-replication topology.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: GeoReplicationRecord) => {
    setEditingId(item.id);
    setEditConflictResolution(item.conflictResolution || 'CRDT');
    setEditRpoSeconds(String(item.rpoSeconds ?? 15));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: GeoReplicationRecord) => {
    const parsedRpo = Number.parseInt(editRpoSeconds, 10);
    if (!Number.isFinite(parsedRpo) || parsedRpo < 0) {
      setErrorMessage('RPO seconds must be a non-negative integer.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await geoReplicationApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        conflictResolution: editConflictResolution,
        rpoSeconds: parsedRpo,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated topology "${item.primaryRegion}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update geo-replication topology.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: GeoReplicationRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await geoReplicationApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted geo-replication topology "${item.primaryRegion}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete geo-replication topology.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r36-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r36-heading" className="text-lg font-semibold text-slate-900">
            R43-F36 — Active-Active Multi-Region Geo-Replication
          </h2>
          <p className="font-mono text-xs text-slate-500">{R36_ENDPOINT}</p>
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
        aria-label="Create geo-replication topology"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r36-primary-region" className="block text-xs font-semibold text-slate-700">
            Primary Region
          </label>
          <input
            id="r36-primary-region"
            type="text"
            required
            value={primaryRegion}
            onChange={(e) => setPrimaryRegion(e.target.value)}
            placeholder="us-east-1"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r36-replica-regions" className="block text-xs font-semibold text-slate-700">
            Replica Regions (comma-separated)
          </label>
          <input
            id="r36-replica-regions"
            type="text"
            required
            value={replicaRegionsText}
            onChange={(e) => setReplicaRegionsText(e.target.value)}
            placeholder="eu-central-1, ap-south-1"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label
            htmlFor="r36-conflict-resolution"
            className="block text-xs font-semibold text-slate-700"
          >
            Conflict Resolution
          </label>
          <select
            id="r36-conflict-resolution"
            value={conflictResolution}
            onChange={(e) => setConflictResolution(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {CONFLICT_RESOLUTION_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r36-rpo-seconds" className="block text-xs font-semibold text-slate-700">
            RPO Seconds
          </label>
          <input
            id="r36-rpo-seconds"
            type="number"
            min={0}
            required
            value={rpoSeconds}
            onChange={(e) => setRpoSeconds(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r36-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r36-status"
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
            {submitting ? 'Creating...' : 'Create Topology'}
          </button>
        </div>
      </form>

      <div aria-label="Geo-replication topologies list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading geo-replication topologies...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No geo-replication topologies configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Primary Region</th>
                  <th scope="col" className="px-4 py-3">Replica Regions</th>
                  <th scope="col" className="px-4 py-3">Conflict Resolution</th>
                  <th scope="col" className="px-4 py-3">RPO (s)</th>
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
                        <div>{item.primaryRegion}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 text-slate-700">
                        {Array.isArray(item.replicaRegions) && item.replicaRegions.length > 0
                          ? item.replicaRegions.join(', ')
                          : '—'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r36-edit-cr-${item.id}`} className="sr-only">
                              Conflict resolution
                            </label>
                            <select
                              id={`r36-edit-cr-${item.id}`}
                              value={editConflictResolution}
                              onChange={(e) => setEditConflictResolution(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {CONFLICT_RESOLUTION_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.conflictResolution}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r36-edit-rpo-${item.id}`} className="sr-only">
                              RPO seconds
                            </label>
                            <input
                              id={`r36-edit-rpo-${item.id}`}
                              type="number"
                              min={0}
                              value={editRpoSeconds}
                              onChange={(e) => setEditRpoSeconds(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.rpoSeconds}s
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r36-edit-status-${item.id}`} className="sr-only">
                              Topology status
                            </label>
                            <select
                              id={`r36-edit-status-${item.id}`}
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
