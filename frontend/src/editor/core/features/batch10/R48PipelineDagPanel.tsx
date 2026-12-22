import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch10AuthConfig,
  Batch10UiState,
  PipelineDagRecord,
  R48_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch10ApiError,
  pipelineDagApi,
} from './batch10Api';

interface R48PipelineDagPanelProps {
  auth: Batch10AuthConfig;
}

const RETRY_POLICY_OPTIONS = ['EXPONENTIAL_BACKOFF', 'FIXED_DELAY', 'NO_RETRY'];
const STATUS_OPTIONS = ['DRAFT', 'ACTIVE', 'VALIDATED', 'DEGRADED', 'ARCHIVED'];

export default function R48PipelineDagPanel({ auth }: R48PipelineDagPanelProps) {
  const [items, setItems] = useState<PipelineDagRecord[]>([]);
  const [uiState, setUiState] = useState<Batch10UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [dagName, setDagName] = useState<string>('ocr-redact-pdfa-pipeline');
  const [nodesCount, setNodesCount] = useState<string>('4');
  const [parallelismLimit, setParallelismLimit] = useState<string>('2');
  const [retryPolicy, setRetryPolicy] = useState<string>('EXPONENTIAL_BACKOFF');
  const [validateAcyclic, setValidateAcyclic] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editParallelismLimit, setEditParallelismLimit] = useState<string>('2');
  const [editRetryPolicy, setEditRetryPolicy] = useState<string>('EXPONENTIAL_BACKOFF');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await pipelineDagApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Pipeline DAG service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch10ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load pipeline DAG definitions.',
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
    const parsedNodes = Number.parseInt(nodesCount, 10);
    const parsedParallelism = Number.parseInt(parallelismLimit, 10);

    if (!dagName.trim()) {
      setErrorMessage('DAG name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedNodes) || parsedNodes < 1 || parsedNodes > 100) {
      setErrorMessage('Nodes count must be an integer between 1 and 100.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedParallelism) || parsedParallelism < 1 || parsedParallelism > 32) {
      setErrorMessage('Parallelism limit must be an integer between 1 and 32.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pipelineDagApi.create(auth, {
        dagName: dagName.trim(),
        nodesCount: parsedNodes,
        parallelismLimit: parsedParallelism,
        retryPolicy,
        validateAcyclic,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created pipeline DAG "${dagName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create pipeline DAG.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PipelineDagRecord) => {
    setEditingId(item.id);
    setEditParallelismLimit(String(item.parallelismLimit ?? 2));
    setEditRetryPolicy(item.retryPolicy || 'EXPONENTIAL_BACKOFF');
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: PipelineDagRecord) => {
    const parsedParallelism = Number.parseInt(editParallelismLimit, 10);
    if (!Number.isFinite(parsedParallelism) || parsedParallelism < 1 || parsedParallelism > 32) {
      setErrorMessage('Parallelism limit must be an integer between 1 and 32.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pipelineDagApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        parallelismLimit: parsedParallelism,
        retryPolicy: editRetryPolicy,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated pipeline DAG "${item.dagName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update pipeline DAG.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: PipelineDagRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pipelineDagApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted pipeline DAG "${item.dagName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete pipeline DAG.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r48-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r48-heading" className="text-lg font-semibold text-slate-900">
            R43-F48 — Visual PDF Pipeline DAG Builder
          </h2>
          <p className="font-mono text-xs text-slate-500">{R48_ENDPOINT}</p>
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
        aria-label="Create pipeline DAG definition"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r48-dag-name" className="block text-xs font-semibold text-slate-700">
            DAG Name
          </label>
          <input
            id="r48-dag-name"
            type="text"
            required
            value={dagName}
            onChange={(e) => setDagName(e.target.value)}
            placeholder="ocr-redact-pdfa-pipeline"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r48-retry-policy" className="block text-xs font-semibold text-slate-700">
            Retry Policy
          </label>
          <select
            id="r48-retry-policy"
            value={retryPolicy}
            onChange={(e) => setRetryPolicy(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {RETRY_POLICY_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r48-nodes-count" className="block text-xs font-semibold text-slate-700">
            Nodes Count (1–100)
          </label>
          <input
            id="r48-nodes-count"
            type="number"
            min={1}
            max={100}
            required
            value={nodesCount}
            onChange={(e) => setNodesCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r48-parallelism" className="block text-xs font-semibold text-slate-700">
            Parallelism Limit (1–32)
          </label>
          <input
            id="r48-parallelism"
            type="number"
            min={1}
            max={32}
            required
            value={parallelismLimit}
            onChange={(e) => setParallelismLimit(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r48-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r48-status"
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

        <div className="flex flex-wrap items-end justify-between gap-4">
          <label htmlFor="r48-acyclic" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r48-acyclic"
              type="checkbox"
              checked={validateAcyclic}
              onChange={(e) => setValidateAcyclic(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Enforce Acyclic Graph
          </label>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Pipeline DAG'}
          </button>
        </div>
      </form>

      <div aria-label="Pipeline DAG definitions list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading pipeline DAG definitions...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No pipeline DAG definitions configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">DAG Name</th>
                  <th scope="col" className="px-4 py-3">Nodes</th>
                  <th scope="col" className="px-4 py-3">Parallelism</th>
                  <th scope="col" className="px-4 py-3">Retry Policy</th>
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
                        <div>{item.dagName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-800">
                        {item.nodesCount} nodes{item.validateAcyclic ? ' · acyclic' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r48-edit-par-${item.id}`} className="sr-only">
                              Parallelism limit
                            </label>
                            <input
                              id={`r48-edit-par-${item.id}`}
                              type="number"
                              min={1}
                              max={32}
                              value={editParallelismLimit}
                              onChange={(e) => setEditParallelismLimit(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.parallelismLimit}x
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r48-edit-retry-${item.id}`} className="sr-only">
                              Retry policy
                            </label>
                            <select
                              id={`r48-edit-retry-${item.id}`}
                              value={editRetryPolicy}
                              onChange={(e) => setEditRetryPolicy(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {RETRY_POLICY_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.retryPolicy}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r48-edit-status-${item.id}`} className="sr-only">
                              DAG status
                            </label>
                            <select
                              id={`r48-edit-status-${item.id}`}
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
