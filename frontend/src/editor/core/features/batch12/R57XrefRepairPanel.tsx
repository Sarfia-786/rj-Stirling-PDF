import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch12AuthConfig,
  Batch12UiState,
  R57_ENDPOINT,
  XrefRepairRecord,
  getUiStateBadgeClasses,
  isBatch12ApiError,
  xrefRepairApi,
} from './batch12Api';

interface R57XrefRepairPanelProps {
  auth: Batch12AuthConfig;
}

const REPAIR_STRATEGY_OPTIONS = [
  'FULL_REBUILD_XREF',
  'LINEAR_SCAN_OBJECTS',
  'TRAILER_RECOVERY',
  'STREAM_REINDEX',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R57XrefRepairPanel({ auth }: R57XrefRepairPanelProps) {
  const [items, setItems] = useState<XrefRepairRecord[]>([]);
  const [uiState, setUiState] = useState<Batch12UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [jobName, setJobName] = useState<string>('truncated-archive-repair-01');
  const [repairStrategy, setRepairStrategy] = useState<string>('FULL_REBUILD_XREF');
  const [maxScanDepth, setMaxScanDepth] = useState<string>('50000');
  const [recoverOrphanObjects, setRecoverOrphanObjects] = useState<boolean>(true);
  const [strictValidation, setStrictValidation] = useState<boolean>(false);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStrategy, setEditStrategy] = useState<string>('FULL_REBUILD_XREF');
  const [editMaxScanDepth, setEditMaxScanDepth] = useState<string>('50000');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await xrefRepairApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'PDF XRef repair service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch12ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load PDF XRef repair jobs.',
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
    const parsedDepth = Number.parseInt(maxScanDepth, 10);

    if (!jobName.trim()) {
      setErrorMessage('Job name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDepth) || parsedDepth < 100 || parsedDepth > 1000000) {
      setErrorMessage('Max scan depth must be an integer between 100 and 1000000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await xrefRepairApi.create(auth, {
        jobName: jobName.trim(),
        repairStrategy,
        maxScanDepth: parsedDepth,
        recoverOrphanObjects,
        strictValidation,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created XRef repair job "${jobName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create XRef repair job.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: XrefRepairRecord) => {
    setEditingId(item.id);
    setEditStrategy(item.repairStrategy || 'FULL_REBUILD_XREF');
    setEditMaxScanDepth(String(item.maxScanDepth ?? 50000));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: XrefRepairRecord) => {
    const parsedDepth = Number.parseInt(editMaxScanDepth, 10);
    if (!Number.isFinite(parsedDepth) || parsedDepth < 100 || parsedDepth > 1000000) {
      setErrorMessage('Max scan depth must be an integer between 100 and 1000000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await xrefRepairApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        repairStrategy: editStrategy,
        maxScanDepth: parsedDepth,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated XRef repair job "${item.jobName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update XRef repair job.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: XrefRepairRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await xrefRepairApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted XRef repair job "${item.jobName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete XRef repair job.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r57-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r57-heading" className="text-lg font-semibold text-slate-900">
            R43-F57 — Corrupt &amp; Truncated PDF XRef Repair
          </h2>
          <p className="font-mono text-xs text-slate-500">{R57_ENDPOINT}</p>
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
        aria-label="Create PDF XRef repair job"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r57-job-name" className="block text-xs font-semibold text-slate-700">
            Job Name
          </label>
          <input
            id="r57-job-name"
            type="text"
            required
            value={jobName}
            onChange={(e) => setJobName(e.target.value)}
            placeholder="truncated-archive-repair-01"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r57-repair-strategy" className="block text-xs font-semibold text-slate-700">
            Repair Strategy
          </label>
          <select
            id="r57-repair-strategy"
            value={repairStrategy}
            onChange={(e) => setRepairStrategy(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {REPAIR_STRATEGY_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r57-max-scan-depth" className="block text-xs font-semibold text-slate-700">
            Max Scan Depth (100–1000000)
          </label>
          <input
            id="r57-max-scan-depth"
            type="number"
            min={100}
            max={1000000}
            required
            value={maxScanDepth}
            onChange={(e) => setMaxScanDepth(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r57-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r57-status"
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

        <div className="flex flex-wrap items-center gap-6">
          <label htmlFor="r57-recover-orphans" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r57-recover-orphans"
              type="checkbox"
              checked={recoverOrphanObjects}
              onChange={(e) => setRecoverOrphanObjects(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Recover Orphan Objects
          </label>

          <label htmlFor="r57-strict-validation" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r57-strict-validation"
              type="checkbox"
              checked={strictValidation}
              onChange={(e) => setStrictValidation(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strict Validation
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Repair Job'}
          </button>
        </div>
      </form>

      <div aria-label="PDF XRef repair jobs list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading PDF XRef repair jobs...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No PDF XRef repair jobs configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Job Name</th>
                  <th scope="col" className="px-4 py-3">Repair Strategy</th>
                  <th scope="col" className="px-4 py-3">Scan Depth</th>
                  <th scope="col" className="px-4 py-3">Options</th>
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
                        <div>{item.jobName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r57-edit-strategy-${item.id}`} className="sr-only">
                              Repair strategy
                            </label>
                            <select
                              id={`r57-edit-strategy-${item.id}`}
                              value={editStrategy}
                              onChange={(e) => setEditStrategy(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {REPAIR_STRATEGY_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.repairStrategy}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r57-edit-depth-${item.id}`} className="sr-only">
                              Max scan depth
                            </label>
                            <input
                              id={`r57-edit-depth-${item.id}`}
                              type="number"
                              min={100}
                              max={1000000}
                              value={editMaxScanDepth}
                              onChange={(e) => setEditMaxScanDepth(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.maxScanDepth}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.recoverOrphanObjects ? 'orphans' : 'no-orphans'}
                        {item.strictValidation ? ' · strict' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r57-edit-status-${item.id}`} className="sr-only">
                              Repair job status
                            </label>
                            <select
                              id={`r57-edit-status-${item.id}`}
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
