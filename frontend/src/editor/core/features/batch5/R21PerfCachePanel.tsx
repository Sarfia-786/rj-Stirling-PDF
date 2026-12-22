import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch5Fetch,
  Batch5ApiError,
  extractList,
  getUiStatusBadgeClasses,
  type Batch5AuthConfig,
  type Batch5UiStatus,
} from './batch5Api';

const ENDPOINT = '/api/v2/rj_stirling_pdf/edge-caching-streaming-latency-optimization';

export interface PerfCachePolicy {
  id: string;
  cacheKey: string;
  routePattern: string;
  ttlSeconds: number;
  baselineP95Ms: number;
  observedP95Ms: number;
  version: number;
  status?: string;
  updatedAt?: string;
}

interface R21PerfCachePanelProps {
  auth: Batch5AuthConfig;
}

export function R21PerfCachePanel({ auth }: R21PerfCachePanelProps) {
  const [items, setItems] = useState<PerfCachePolicy[]>([]);
  const [uiStatus, setUiStatus] = useState<Batch5UiStatus>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading edge cache policies...');
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [cacheKey, setCacheKey] = useState<string>('pdf-render-v2');
  const [routePattern, setRoutePattern] = useState<string>('/api/v1/convert/*');
  const [ttlSeconds, setTtlSeconds] = useState<string>('300');
  const [baselineP95Ms, setBaselineP95Ms] = useState<string>('450');
  const [observedP95Ms, setObservedP95Ms] = useState<string>('180');
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Edit form state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editExpectedVersion, setEditExpectedVersion] = useState<string>('0');
  const [editObservedP95Ms, setEditObservedP95Ms] = useState<string>('150');
  const [editTtlSeconds, setEditTtlSeconds] = useState<string>('300');

  const evaluateCollectionStatus = useCallback(
    (list: PerfCachePolicy[], apiDegraded: boolean): { status: Batch5UiStatus; msg: string } => {
      if (apiDegraded) {
        return {
          status: 'degraded',
          msg: `Upstream reported degraded latency telemetry (${list.length} policies loaded).`,
        };
      }
      if (list.length === 0) {
        return {
          status: 'empty',
          msg: 'No edge cache policies configured for this tenant yet.',
        };
      }
      const hasRegression = list.some((p) => p.observedP95Ms > p.baselineP95Ms);
      if (hasRegression) {
        return {
          status: 'degraded',
          msg: `Degraded: One or more routes exceed baseline P95 latency across ${list.length} active policies.`,
        };
      }
      return {
        status: 'active',
        msg: `${list.length} edge cache ${list.length === 1 ? 'policy' : 'policies'} active within P95 SLO.`,
      };
    },
    []
  );

  const loadPolicies = useCallback(
    async (preserveSuccess = false) => {
      setUiStatus('loading');
      setErrorBanner(null);
      try {
        const res = await batch5Fetch<unknown>(ENDPOINT, auth, { method: 'GET' });
        const list = extractList<PerfCachePolicy>(res.data);
        setItems(list);
        setLastCorrelationId(res.correlationId);
        if (!preserveSuccess) {
          const next = evaluateCollectionStatus(list, res.degraded);
          setUiStatus(next.status);
          setStatusMessage(next.msg);
        }
      } catch (err) {
        if (err instanceof Batch5ApiError) {
          setLastCorrelationId(err.correlationId);
          setErrorBanner(`[${err.code}] ${err.message}`);
          setUiStatus(err.degraded ? 'degraded' : 'error');
          setStatusMessage(err.degraded ? 'Service degraded while fetching cache policies.' : 'Failed to fetch cache policies.');
        } else {
          setErrorBanner('Unexpected error while fetching edge cache policies.');
          setUiStatus('error');
          setStatusMessage('Failed to fetch cache policies.');
        }
      }
    },
    [auth, evaluateCollectionStatus]
  );

  useEffect(() => {
    void loadPolicies(false);
  }, [loadPolicies]);

  const handleCreate = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setSubmitting(true);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        cacheKey: cacheKey.trim(),
        routePattern: routePattern.trim(),
        ttlSeconds: Number(ttlSeconds),
        baselineP95Ms: Number(baselineP95Ms),
        observedP95Ms: Number(observedP95Ms),
      };
      const res = await batch5Fetch<PerfCachePolicy>(ENDPOINT, auth, {
        method: 'POST',
        body: payload,
      });
      setLastCorrelationId(res.correlationId);
      setUiStatus('success');
      setStatusMessage(`Created edge cache policy "${payload.cacheKey}" successfully.`);
      await loadPolicies(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to create edge cache policy.');
        setUiStatus('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PerfCachePolicy) => {
    setEditingId(item.id);
    setEditExpectedVersion(String(item.version ?? 0));
    setEditObservedP95Ms(String(item.observedP95Ms));
    setEditTtlSeconds(String(item.ttlSeconds));
  };

  const handleUpdate = async (e: FormEvent<HTMLFormElement>, id: string) => {
    e.preventDefault();
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        expectedVersion: Number(editExpectedVersion),
        observedP95Ms: Number(editObservedP95Ms),
        ttlSeconds: Number(editTtlSeconds),
      };
      const res = await batch5Fetch<PerfCachePolicy>(`${ENDPOINT}/${encodeURIComponent(id)}`, auth, {
        method: 'PATCH',
        body: payload,
      });
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated policy "${id}" (observed P95: ${payload.observedP95Ms}ms, TTL: ${payload.ttlSeconds}s).`);
      await loadPolicies(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to update edge cache policy.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const res = await batch5Fetch<void>(`${ENDPOINT}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setLastCorrelationId(res.correlationId);
      if (editingId === id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted edge cache policy "${id}".`);
      await loadPolicies(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to delete edge cache policy.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r21-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-start justify-between gap-4 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r21-heading" className="text-xl font-semibold text-slate-900">
            R43-F21: Edge Caching, Streaming &amp; Latency Optimization
          </h2>
          <p className="mt-1 text-sm text-slate-600">
            Manage edge TTL rules, streaming route patterns, and P95 latency SLO observations.
          </p>
        </div>
        <div className="flex items-center gap-3">
          <span
            role="status"
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-3 py-1 text-xs font-semibold uppercase tracking-wide ${getUiStatusBadgeClasses(uiStatus)}`}
          >
            State: {uiStatus}
          </span>
          <button
            type="button"
            onClick={() => void loadPolicies(false)}
            disabled={uiStatus === 'loading'}
            className="rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </header>

      <div
        role="status"
        aria-live="polite"
        className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-slate-50 px-4 py-2.5 text-sm text-slate-700"
      >
        <span>{statusMessage}</span>
        {lastCorrelationId && (
          <span className="font-mono text-xs text-slate-500">
            Correlation: {lastCorrelationId}
          </span>
        )}
      </div>

      {errorBanner && (
        <div
          role="alert"
          aria-live="assertive"
          className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800"
        >
          {errorBanner}
        </div>
      )}

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create edge cache policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-5"
      >
        <div className="md:col-span-5">
          <h3 className="text-sm font-semibold text-slate-800">Create Cache Policy</h3>
        </div>
        <div>
          <label htmlFor="r21-cache-key" className="block text-xs font-medium text-slate-700">
            Cache Key
          </label>
          <input
            id="r21-cache-key"
            type="text"
            required
            value={cacheKey}
            onChange={(e) => setCacheKey(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r21-route-pattern" className="block text-xs font-medium text-slate-700">
            Route Pattern
          </label>
          <input
            id="r21-route-pattern"
            type="text"
            required
            value={routePattern}
            onChange={(e) => setRoutePattern(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r21-ttl" className="block text-xs font-medium text-slate-700">
            TTL (seconds)
          </label>
          <input
            id="r21-ttl"
            type="number"
            min={1}
            required
            value={ttlSeconds}
            onChange={(e) => setTtlSeconds(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r21-baseline" className="block text-xs font-medium text-slate-700">
            Baseline P95 (ms)
          </label>
          <input
            id="r21-baseline"
            type="number"
            min={1}
            required
            value={baselineP95Ms}
            onChange={(e) => setBaselineP95Ms(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r21-observed" className="block text-xs font-medium text-slate-700">
            Observed P95 (ms)
          </label>
          <input
            id="r21-observed"
            type="number"
            min={0}
            required
            value={observedP95Ms}
            onChange={(e) => setObservedP95Ms(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-5 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-lg bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Policy'}
          </button>
        </div>
      </form>

      {uiStatus === 'loading' && items.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Fetching edge cache policies...
        </div>
      ) : items.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No edge cache policies found. Create one above to begin tracking latency optimization.
        </div>
      ) : (
        <div className="overflow-x-auto rounded-lg border border-slate-200">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-4 py-3">Cache Key / Route</th>
                <th scope="col" className="px-4 py-3">TTL</th>
                <th scope="col" className="px-4 py-3">Baseline vs Observed P95</th>
                <th scope="col" className="px-4 py-3">Version</th>
                <th scope="col" className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-200 bg-white">
              {items.map((item) => {
                const isDegraded = item.observedP95Ms > item.baselineP95Ms;
                const isEditing = editingId === item.id;
                return (
                  <tr key={item.id} className={isDegraded ? 'bg-amber-50/40' : undefined}>
                    <td className="px-4 py-3">
                      <div className="font-medium text-slate-900">{item.cacheKey}</div>
                      <div className="font-mono text-xs text-slate-500">{item.routePattern}</div>
                    </td>
                    <td className="px-4 py-3 text-slate-700">{item.ttlSeconds}s</td>
                    <td className="px-4 py-3">
                      <span className="text-slate-700">
                        {item.baselineP95Ms}ms &rarr;{' '}
                        <strong className={isDegraded ? 'text-amber-700' : 'text-emerald-700'}>
                          {item.observedP95Ms}ms
                        </strong>
                      </span>
                      {isDegraded && (
                        <span className="ml-2 inline-block rounded bg-amber-100 px-1.5 py-0.5 text-xs font-medium text-amber-800">
                          Degraded
                        </span>
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-600">v{item.version ?? 0}</td>
                    <td className="px-4 py-3 text-right">
                      {isEditing ? (
                        <form
                          onSubmit={(e) => void handleUpdate(e, item.id)}
                          aria-label={`Update cache policy ${item.cacheKey}`}
                          className="flex flex-wrap items-center justify-end gap-2"
                        >
                          <label className="sr-only" htmlFor={`r21-ver-${item.id}`}>Expected Version</label>
                          <input
                            id={`r21-ver-${item.id}`}
                            type="number"
                            value={editExpectedVersion}
                            onChange={(e) => setEditExpectedVersion(e.target.value)}
                            title="Expected Version"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r21-obs-${item.id}`}>Observed P95 ms</label>
                          <input
                            id={`r21-obs-${item.id}`}
                            type="number"
                            value={editObservedP95Ms}
                            onChange={(e) => setEditObservedP95Ms(e.target.value)}
                            title="Observed P95 ms"
                            className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r21-ttl-${item.id}`}>TTL seconds</label>
                          <input
                            id={`r21-ttl-${item.id}`}
                            type="number"
                            value={editTtlSeconds}
                            onChange={(e) => setEditTtlSeconds(e.target.value)}
                            title="TTL seconds"
                            className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <button
                            type="submit"
                            disabled={busyId === item.id}
                            className="rounded bg-indigo-600 px-2.5 py-1 text-xs font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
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
                        </form>
                      ) : (
                        <div className="flex justify-end gap-2">
                          <button
                            type="button"
                            onClick={() => startEdit(item)}
                            disabled={busyId === item.id}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Update
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleDelete(item.id)}
                            disabled={busyId === item.id}
                            className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                          >
                            Delete
                          </button>
                        </div>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

export default R21PerfCachePanel;
