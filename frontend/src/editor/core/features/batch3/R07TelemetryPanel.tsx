import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch3Fetch,
  extractListItems,
  formatErrorMessage,
  uiStateBadgeClasses,
  type Batch3AuthConfig,
  type PanelUiState,
} from './batch3Api';

const BASE_PATH = '/api/v2/rj_stirling_pdf/r07-telemetry-error-usage-metering-hook';

export interface TelemetryWindowRecord {
  id: string;
  version?: number;
  serviceName: string;
  windowMinutes: number;
  errorRateBudget: number;
  p95LatencyBudgetMs: number;
  sampleRate: number;
  observedLatencyMs: number;
  errorCount: number;
  requestCount: number;
  status?: string;
  updatedAt?: string;
}

interface R07TelemetryPanelProps {
  auth: Batch3AuthConfig;
}

export default function R07TelemetryPanel({ auth }: R07TelemetryPanelProps) {
  const [windows, setWindows] = useState<TelemetryWindowRecord[]>([]);
  const [uiState, setUiState] = useState<PanelUiState>('loading');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // Create form state
  const [serviceName, setServiceName] = useState('pdf-render-pipeline');
  const [windowMinutes, setWindowMinutes] = useState('15');
  const [errorRateBudget, setErrorRateBudget] = useState('0.02');
  const [p95LatencyBudgetMs, setP95LatencyBudgetMs] = useState('500');
  const [sampleRate, setSampleRate] = useState('1.0');
  const [observedLatencyMs, setObservedLatencyMs] = useState('240');
  const [errorCount, setErrorCount] = useState('1');
  const [requestCount, setRequestCount] = useState('200');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editObservedLatencyMs, setEditObservedLatencyMs] = useState('');
  const [editErrorCount, setEditErrorCount] = useState('');
  const [editRequestCount, setEditRequestCount] = useState('');

  const computeListState = useCallback((items: TelemetryWindowRecord[], wasMutation = false): PanelUiState => {
    if (items.length === 0) {
      return 'empty';
    }
    const hasDegraded = items.some((item) => {
      const errorRate = item.requestCount > 0 ? item.errorCount / item.requestCount : 0;
      const statusUpper = (item.status ?? '').toUpperCase();
      return (
        errorRate > item.errorRateBudget ||
        item.observedLatencyMs > item.p95LatencyBudgetMs ||
        statusUpper === 'DEGRADED' ||
        statusUpper === 'BREACHED'
      );
    });
    if (hasDegraded) {
      return 'degraded';
    }
    return wasMutation ? 'success' : 'active';
  }, []);

  const fetchWindows = useCallback(
    async (afterMutation = false) => {
      setUiState('loading');
      setErrorMessage(null);
      try {
        const raw = await batch3Fetch<unknown>(BASE_PATH, auth, { method: 'GET' });
        const list = extractListItems<TelemetryWindowRecord>(raw);
        setWindows(list);
        setUiState(computeListState(list, afterMutation));
      } catch (err) {
        setErrorMessage(formatErrorMessage(err));
        setUiState('error');
      }
    },
    [auth, computeListState],
  );

  useEffect(() => {
    void fetchWindows(false);
  }, [fetchWindows]);

  const handleCreate = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setSubmitting(true);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<TelemetryWindowRecord>(BASE_PATH, auth, {
        method: 'POST',
        body: {
          serviceName: serviceName.trim(),
          windowMinutes: Number(windowMinutes),
          errorRateBudget: Number(errorRateBudget),
          p95LatencyBudgetMs: Number(p95LatencyBudgetMs),
          sampleRate: Number(sampleRate),
          observedLatencyMs: Number(observedLatencyMs),
          errorCount: Number(errorCount),
          requestCount: Number(requestCount),
        },
      });
      setStatusMessage(`Created telemetry SLO window for "${serviceName.trim()}".`);
      await fetchWindows(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const beginEdit = (item: TelemetryWindowRecord) => {
    setEditingId(item.id);
    setEditObservedLatencyMs(String(item.observedLatencyMs));
    setEditErrorCount(String(item.errorCount));
    setEditRequestCount(String(item.requestCount));
    setErrorMessage(null);
  };

  const handleUpdate = async (item: TelemetryWindowRecord) => {
    setBusyId(item.id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<TelemetryWindowRecord>(`${BASE_PATH}/${encodeURIComponent(item.id)}`, auth, {
        method: 'PATCH',
        body: {
          expectedVersion: item.version ?? 1,
          observedLatencyMs: Number(editObservedLatencyMs),
          errorCount: Number(editErrorCount),
          requestCount: Number(editRequestCount),
        },
      });
      setEditingId(null);
      setStatusMessage(`Updated telemetry window ${item.id}.`);
      await fetchWindows(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<void>(`${BASE_PATH}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setStatusMessage(`Deleted telemetry window ${id}.`);
      await fetchWindows(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      role="region"
      aria-labelledby="r07-telemetry-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r07-telemetry-heading" className="text-lg font-semibold text-slate-900">
            R43-F11 · Telemetry &amp; SLO Metering
          </h2>
          <p className="text-sm text-slate-600">
            Track rolling SLO windows, error budgets, and P95 latency thresholds.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold uppercase tracking-wide ${uiStateBadgeClasses(uiState)}`}
          >
            State: {uiState}
          </span>
          <button
            type="button"
            onClick={() => void fetchWindows(false)}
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
          {errorMessage}
        </div>
      )}

      {statusMessage && !errorMessage && (
        <div
          aria-live="polite"
          className="rounded-lg border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800"
        >
          {statusMessage}
        </div>
      )}

      {uiState === 'degraded' && (
        <div
          role="alert"
          className="rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-sm text-amber-900"
        >
          Degraded SLO alert: one or more telemetry windows exceed their error rate or P95 latency budget.
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Create telemetry SLO window"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-4"
      >
        <div>
          <label htmlFor="r07-service-name" className="block text-xs font-medium text-slate-700">
            Service Name
          </label>
          <input
            id="r07-service-name"
            type="text"
            required
            value={serviceName}
            onChange={(e) => setServiceName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-window-minutes" className="block text-xs font-medium text-slate-700">
            Window (min)
          </label>
          <input
            id="r07-window-minutes"
            type="number"
            min="1"
            required
            value={windowMinutes}
            onChange={(e) => setWindowMinutes(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-error-budget" className="block text-xs font-medium text-slate-700">
            Error Rate Budget
          </label>
          <input
            id="r07-error-budget"
            type="number"
            step="0.001"
            min="0"
            max="1"
            required
            value={errorRateBudget}
            onChange={(e) => setErrorRateBudget(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-latency-budget" className="block text-xs font-medium text-slate-700">
            P95 Latency Budget (ms)
          </label>
          <input
            id="r07-latency-budget"
            type="number"
            min="1"
            required
            value={p95LatencyBudgetMs}
            onChange={(e) => setP95LatencyBudgetMs(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-sample-rate" className="block text-xs font-medium text-slate-700">
            Sample Rate
          </label>
          <input
            id="r07-sample-rate"
            type="number"
            step="0.05"
            min="0"
            max="1"
            required
            value={sampleRate}
            onChange={(e) => setSampleRate(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-observed-latency" className="block text-xs font-medium text-slate-700">
            Observed Latency (ms)
          </label>
          <input
            id="r07-observed-latency"
            type="number"
            min="0"
            required
            value={observedLatencyMs}
            onChange={(e) => setObservedLatencyMs(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-error-count" className="block text-xs font-medium text-slate-700">
            Error Count
          </label>
          <input
            id="r07-error-count"
            type="number"
            min="0"
            required
            value={errorCount}
            onChange={(e) => setErrorCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r07-request-count" className="block text-xs font-medium text-slate-700">
            Request Count
          </label>
          <input
            id="r07-request-count"
            type="number"
            min="0"
            required
            value={requestCount}
            onChange={(e) => setRequestCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-4 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Telemetry Window'}
          </button>
        </div>
      </form>

      <div aria-live="polite" className="space-y-3">
        {uiState === 'loading' && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 p-4 text-sm text-blue-700">
            Loading telemetry metering windows...
          </p>
        )}

        {uiState === 'empty' && (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            No telemetry windows found for this tenant. Create one above to begin SLO metering.
          </p>
        )}

        {windows.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th className="px-4 py-3">Service</th>
                  <th className="px-4 py-3">Window / Sample</th>
                  <th className="px-4 py-3">Latency (Obs / Budget)</th>
                  <th className="px-4 py-3">Errors / Requests</th>
                  <th className="px-4 py-3">Version</th>
                  <th className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100 bg-white">
                {windows.map((item) => {
                  const errorRate = item.requestCount > 0 ? item.errorCount / item.requestCount : 0;
                  const breached =
                    errorRate > item.errorRateBudget ||
                    item.observedLatencyMs > item.p95LatencyBudgetMs;
                  const isEditing = editingId === item.id;

                  return (
                    <tr key={item.id} className={breached ? 'bg-amber-50/50' : undefined}>
                      <td className="px-4 py-3 font-medium text-slate-900">
                        <div>{item.serviceName}</div>
                        <div className="text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 text-slate-700">
                        {item.windowMinutes}m · {(item.sampleRate * 100).toFixed(0)}%
                      </td>
                      <td className="px-4 py-3 text-slate-700">
                        {isEditing ? (
                          <input
                            aria-label={`Observed latency for ${item.serviceName}`}
                            type="number"
                            min="0"
                            value={editObservedLatencyMs}
                            onChange={(e) => setEditObservedLatencyMs(e.target.value)}
                            className="w-24 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                        ) : (
                          <span>
                            {item.observedLatencyMs}ms / {item.p95LatencyBudgetMs}ms
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-slate-700">
                        {isEditing ? (
                          <div className="flex items-center gap-1">
                            <input
                              aria-label={`Error count for ${item.serviceName}`}
                              type="number"
                              min="0"
                              value={editErrorCount}
                              onChange={(e) => setEditErrorCount(e.target.value)}
                              className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                            />
                            <span>/</span>
                            <input
                              aria-label={`Request count for ${item.serviceName}`}
                              type="number"
                              min="0"
                              value={editRequestCount}
                              onChange={(e) => setEditRequestCount(e.target.value)}
                              className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                            />
                          </div>
                        ) : (
                          <span>
                            {item.errorCount} / {item.requestCount} ({(errorRate * 100).toFixed(2)}% vs{' '}
                            {(item.errorRateBudget * 100).toFixed(2)}%)
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-slate-600">v{item.version ?? 1}</td>
                      <td className="px-4 py-3 text-right">
                        <div className="flex justify-end gap-2">
                          {isEditing ? (
                            <>
                              <button
                                type="button"
                                disabled={busyId === item.id}
                                onClick={() => void handleUpdate(item)}
                                className="rounded bg-emerald-600 px-2.5 py-1 text-xs font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
                              >
                                Save
                              </button>
                              <button
                                type="button"
                                onClick={() => setEditingId(null)}
                                className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                              >
                                Cancel
                              </button>
                            </>
                          ) : (
                            <button
                              type="button"
                              onClick={() => beginEdit(item)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                            >
                              Update
                            </button>
                          )}
                          <button
                            type="button"
                            disabled={busyId === item.id}
                            onClick={() => void handleDelete(item.id)}
                            className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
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
