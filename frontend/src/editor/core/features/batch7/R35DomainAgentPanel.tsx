import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch7AuthConfig,
  Batch7UiState,
  R35_ENDPOINT,
  batch7Fetch,
  extractCollection,
  generateIdempotencyKey,
  getUiStateBadgeClasses,
  isBatch7ApiError,
} from './batch7Api';

export interface DomainAgentRecord {
  id: string;
  agentName: string;
  goalPrompt: string;
  maxIterations: number;
  targetLatencyMs: number;
  baselineLatencyMs: number;
  observedLatencyMs?: number;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

interface R35DomainAgentPanelProps {
  auth: Batch7AuthConfig;
}

const STATUS_OPTIONS = ['ACTIVE', 'OPTIMIZING', 'CONVERGED', 'DEGRADED', 'PAUSED', 'STOPPED'];

export default function R35DomainAgentPanel({ auth }: R35DomainAgentPanelProps) {
  const [items, setItems] = useState<DomainAgentRecord[]>([]);
  const [uiState, setUiState] = useState<Batch7UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [agentName, setAgentName] = useState<string>('pdf-pipeline-optimizer-v2');
  const [goalPrompt, setGoalPrompt] = useState<string>(
    'Minimize OCR + compression p95 latency while keeping fidelity >= 99.2%.',
  );
  const [maxIterations, setMaxIterations] = useState<string>('12');
  const [targetLatencyMs, setTargetLatencyMs] = useState<string>('450');
  const [baselineLatencyMs, setBaselineLatencyMs] = useState<string>('920');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStatus, setEditStatus] = useState<string>('OPTIMIZING');
  const [editObservedLatencyMs, setEditObservedLatencyMs] = useState<string>('480');

  const loadAgents = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await batch7Fetch<unknown>(R35_ENDPOINT, auth, { method: 'GET' });
        const list = extractCollection<DomainAgentRecord>(res.data);
        setItems(list);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Autonomous agent controller is degraded; showing last known states.');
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
          setErrorMessage(err instanceof Error ? err.message : 'Failed to load domain agents.');
          setUiState('error');
        }
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadAgents();
  }, [loadAgents]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const iterations = Number.parseInt(maxIterations, 10);
    const targetMs = Number.parseInt(targetLatencyMs, 10);
    const baselineMs = Number.parseInt(baselineLatencyMs, 10);

    if (!agentName.trim() || !goalPrompt.trim()) {
      setErrorMessage('Agent name and goal prompt are required.');
      setUiState('error');
      return;
    }
    if (
      !Number.isFinite(iterations) ||
      iterations <= 0 ||
      !Number.isFinite(targetMs) ||
      targetMs <= 0 ||
      !Number.isFinite(baselineMs) ||
      baselineMs <= 0
    ) {
      setErrorMessage('Max iterations, target latency, and baseline latency must be positive numbers.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<DomainAgentRecord>(R35_ENDPOINT, auth, {
        method: 'POST',
        idempotencyKey: generateIdempotencyKey('r35-create'),
        body: {
          agentName: agentName.trim(),
          goalPrompt: goalPrompt.trim(),
          maxIterations: iterations,
          targetLatencyMs: targetMs,
          baselineLatencyMs: baselineMs,
        },
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created autonomous domain agent "${agentName.trim()}".`);
      await loadAgents(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to create domain agent.');
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: DomainAgentRecord) => {
    setEditingId(item.id);
    setEditStatus(item.status || 'OPTIMIZING');
    setEditObservedLatencyMs(String(item.observedLatencyMs ?? item.targetLatencyMs ?? 450));
    setErrorMessage('');
  };

  const handleUpdate = async (item: DomainAgentRecord) => {
    const observedMs = Number.parseInt(editObservedLatencyMs, 10);
    if (!Number.isFinite(observedMs) || observedMs <= 0) {
      setErrorMessage('Observed latency (ms) must be a positive number.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<DomainAgentRecord>(
        `${R35_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'PATCH',
          idempotencyKey: generateIdempotencyKey('r35-patch'),
          body: {
            expectedVersion: item.version ?? 0,
            status: editStatus,
            observedLatencyMs: observedMs,
          },
        },
      );
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(
        `Updated agent "${item.agentName}" (${editStatus}, observed ${observedMs} ms).`,
      );
      await loadAgents(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to update domain agent.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: DomainAgentRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<void>(
        `${R35_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'DELETE',
          idempotencyKey: generateIdempotencyKey('r35-del'),
        },
      );
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted autonomous domain agent "${item.agentName}".`);
      await loadAgents(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to delete domain agent.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r35-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r35-heading" className="text-lg font-semibold text-slate-900">
            R43-F35 — Self-Optimizing Autonomous Domain Agent v2
          </h2>
          <p className="text-xs text-slate-500 font-mono">{R35_ENDPOINT}</p>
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
            onClick={() => void loadAgents()}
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
        aria-label="Create self-optimizing domain agent"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div className="md:col-span-3">
          <label htmlFor="r35-agent-name" className="block text-xs font-semibold text-slate-700">
            Agent Name
          </label>
          <input
            id="r35-agent-name"
            type="text"
            required
            value={agentName}
            onChange={(e) => setAgentName(e.target.value)}
            placeholder="pdf-pipeline-optimizer-v2"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-3">
          <label htmlFor="r35-goal-prompt" className="block text-xs font-semibold text-slate-700">
            Goal Prompt
          </label>
          <textarea
            id="r35-goal-prompt"
            rows={2}
            required
            value={goalPrompt}
            onChange={(e) => setGoalPrompt(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r35-max-iterations" className="block text-xs font-semibold text-slate-700">
            Max Iterations
          </label>
          <input
            id="r35-max-iterations"
            type="number"
            min={1}
            max={500}
            required
            value={maxIterations}
            onChange={(e) => setMaxIterations(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r35-target-latency" className="block text-xs font-semibold text-slate-700">
            Target Latency (ms)
          </label>
          <input
            id="r35-target-latency"
            type="number"
            min={1}
            required
            value={targetLatencyMs}
            onChange={(e) => setTargetLatencyMs(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r35-baseline-latency" className="block text-xs font-semibold text-slate-700">
            Baseline Latency (ms)
          </label>
          <input
            id="r35-baseline-latency"
            type="number"
            min={1}
            required
            value={baselineLatencyMs}
            onChange={(e) => setBaselineLatencyMs(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex justify-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Agent'}
          </button>
        </div>
      </form>

      <div aria-label="Autonomous domain agents list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading autonomous domain agents...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No autonomous domain agents configured yet. Create one above.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Agent &amp; Goal</th>
                  <th scope="col" className="px-4 py-3">Latency (Base / Target / Obs)</th>
                  <th scope="col" className="px-4 py-3">Max Iter</th>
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
                        <div>{item.agentName}</div>
                        <div className="max-w-xs truncate text-xs text-slate-500" title={item.goalPrompt}>
                          {item.goalPrompt}
                        </div>
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        <div>
                          Base: {item.baselineLatencyMs} ms / Target: {item.targetLatencyMs} ms
                        </div>
                        {isEditing ? (
                          <div className="mt-1 flex items-center gap-1.5">
                            <label htmlFor={`r35-obs-${item.id}`} className="text-[11px] font-medium text-slate-600">
                              Obs (ms):
                            </label>
                            <input
                              id={`r35-obs-${item.id}`}
                              type="number"
                              min={1}
                              value={editObservedLatencyMs}
                              onChange={(e) => setEditObservedLatencyMs(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </div>
                        ) : (
                          <div className="font-mono text-slate-600">
                            Observed: {item.observedLatencyMs !== undefined ? `${item.observedLatencyMs} ms` : '—'}
                          </div>
                        )}
                      </td>
                      <td className="px-4 py-3 text-slate-800">{item.maxIterations}</td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <div>
                            <label htmlFor={`r35-status-${item.id}`} className="sr-only">
                              Agent status
                            </label>
                            <select
                              id={`r35-status-${item.id}`}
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
