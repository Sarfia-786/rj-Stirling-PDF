import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch14AuthConfig,
  Batch14UiState,
  Batch14UsageMetrics,
  R70_ENDPOINT,
  RamOnlyRecord,
  getUiStateBadgeClasses,
  isBatch14ApiError,
  ramOnlyApi,
} from './batch14Api';

interface R70RamOnlyPanelProps {
  auth: Batch14AuthConfig;
}

const MEMORY_GUARD_OPTIONS = [
  'STRICT_RAM_ONLY_ZERO_DISK',
  'EPHEMERAL_LOCKED_PAGES',
  'AIRGAP_TEMP_SHRED',
  'AUDIT_ENFORCED_RAM',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R70RamOnlyPanel({ auth }: R70RamOnlyPanelProps) {
  const [items, setItems] = useState<RamOnlyRecord[]>([]);
  const [usage, setUsage] = useState<Batch14UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch14UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [sessionPolicyName, setSessionPolicyName] = useState<string>('zero-disk-classified');
  const [memoryGuardMode, setMemoryGuardMode] = useState<string>('STRICT_RAM_ONLY_ZERO_DISK');
  const [maxMemoryMb, setMaxMemoryMb] = useState<string>('512');
  const [zeroizeOnComplete, setZeroizeOnComplete] = useState<boolean>(true);
  const [blockTempDiskSpill, setBlockTempDiskSpill] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editMemoryGuardMode, setEditMemoryGuardMode] = useState<string>('STRICT_RAM_ONLY_ZERO_DISK');
  const [editMaxMemoryMb, setEditMaxMemoryMb] = useState<string>('512');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await ramOnlyApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'RAM-only ephemeral service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch14ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load RAM-only ephemeral policies.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await ramOnlyApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch14ApiError(err)) {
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
    const parsedMem = Number.parseInt(maxMemoryMb, 10);

    if (!sessionPolicyName.trim()) {
      setErrorMessage('Session policy name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedMem) || parsedMem < 16 || parsedMem > 16384) {
      setErrorMessage('Max memory (MB) must be an integer between 16 and 16384.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await ramOnlyApi.create(auth, {
        sessionPolicyName: sessionPolicyName.trim(),
        memoryGuardMode,
        maxMemoryMb: parsedMem,
        zeroizeOnComplete,
        blockTempDiskSpill,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created RAM-only policy "${sessionPolicyName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create RAM-only ephemeral policy.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: RamOnlyRecord) => {
    setEditingId(item.id);
    setEditMemoryGuardMode(item.memoryGuardMode || 'STRICT_RAM_ONLY_ZERO_DISK');
    setEditMaxMemoryMb(String(item.maxMemoryMb ?? 512));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: RamOnlyRecord) => {
    const parsedMem = Number.parseInt(editMaxMemoryMb, 10);
    if (!Number.isFinite(parsedMem) || parsedMem < 16 || parsedMem > 16384) {
      setErrorMessage('Max memory (MB) must be an integer between 16 and 16384.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await ramOnlyApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        memoryGuardMode: editMemoryGuardMode,
        maxMemoryMb: parsedMem,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated RAM-only policy "${item.sessionPolicyName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update RAM-only ephemeral policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: RamOnlyRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await ramOnlyApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted RAM-only policy "${item.sessionPolicyName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete RAM-only ephemeral policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r70-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r70-heading" className="text-lg font-semibold text-slate-900">
            R43-F70 — RAM-Only Zero-Disk Ephemeral Mode
          </h2>
          <p className="font-mono text-xs text-slate-500">{R70_ENDPOINT}</p>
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
        aria-label="Create RAM-only ephemeral policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r70-policy-name" className="block text-xs font-semibold text-slate-700">
            Session Policy Name
          </label>
          <input
            id="r70-policy-name"
            type="text"
            required
            value={sessionPolicyName}
            onChange={(e) => setSessionPolicyName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r70-guard-mode" className="block text-xs font-semibold text-slate-700">
            Memory Guard Mode
          </label>
          <select
            id="r70-guard-mode"
            value={memoryGuardMode}
            onChange={(e) => setMemoryGuardMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {MEMORY_GUARD_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r70-max-memory" className="block text-xs font-semibold text-slate-700">
            Max Memory (MB)
          </label>
          <input
            id="r70-max-memory"
            type="number"
            min={16}
            max={16384}
            value={maxMemoryMb}
            onChange={(e) => setMaxMemoryMb(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r70-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r70-status"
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

        <div className="flex flex-col justify-center gap-2 pt-4 md:col-span-2">
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={zeroizeOnComplete}
              onChange={(e) => setZeroizeOnComplete(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Zeroize Memory Buffers on Complete
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={blockTempDiskSpill}
              onChange={(e) => setBlockTempDiskSpill(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Block Temporary Disk Spillover
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Ephemeral Policy'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Policy Name</th>
              <th className="px-4 py-3">Memory Guard</th>
              <th className="px-4 py-3">Max RAM</th>
              <th className="px-4 py-3">Safety Flags</th>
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
                    ? 'Loading RAM-only ephemeral policies...'
                    : 'No RAM-only ephemeral policies found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.sessionPolicyName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit memory guard mode for ${item.sessionPolicyName}`}
                          value={editMemoryGuardMode}
                          onChange={(e) => setEditMemoryGuardMode(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {MEMORY_GUARD_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.memoryGuardMode
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max memory MB for ${item.sessionPolicyName}`}
                          type="number"
                          min={16}
                          max={16384}
                          value={editMaxMemoryMb}
                          onChange={(e) => setEditMaxMemoryMb(e.target.value)}
                          className="w-24 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.maxMemoryMb} MB`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.zeroizeOnComplete ? 'Zeroize' : 'NoZeroize'} ·{' '}
                      {item.blockTempDiskSpill ? 'NoDiskSpill' : 'AllowSpill'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.sessionPolicyName}`}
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
