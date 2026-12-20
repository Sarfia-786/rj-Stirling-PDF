import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch5Fetch,
  Batch5ApiError,
  extractList,
  getUiStatusBadgeClasses,
  type Batch5AuthConfig,
  type Batch5UiStatus,
} from './batch5Api';

const ENDPOINT = '/api/v2/rj_stirling_pdf/r37-embedded-analytics-executive-dashboards';

export interface AnalyticsDashboardRecord {
  id: string;
  dashboardKey: string;
  title: string;
  cronSchedule: string;
  widgetCount: number;
  ttlMinutes: number;
  status: string;
  version: number;
  updatedAt?: string;
}

interface R23AnalyticsPanelProps {
  auth: Batch5AuthConfig;
}

const DASHBOARD_STATUSES = ['ACTIVE', 'PAUSED', 'DEGRADED', 'ARCHIVED'] as const;

export function R23AnalyticsPanel({ auth }: R23AnalyticsPanelProps) {
  const [dashboards, setDashboards] = useState<AnalyticsDashboardRecord[]>([]);
  const [uiStatus, setUiStatus] = useState<Batch5UiStatus>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading embedded analytics dashboards...');
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [dashboardKey, setDashboardKey] = useState<string>('exec-pdf-throughput');
  const [title, setTitle] = useState<string>('Executive PDF Throughput');
  const [cronSchedule, setCronSchedule] = useState<string>('0 */15 * * *');
  const [widgetCount, setWidgetCount] = useState<string>('6');
  const [ttlMinutes, setTtlMinutes] = useState<string>('30');
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Edit form state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editExpectedVersion, setEditExpectedVersion] = useState<string>('0');
  const [editCronSchedule, setEditCronSchedule] = useState<string>('0 */15 * * *');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const evaluateDashboardStatus = useCallback(
    (list: AnalyticsDashboardRecord[], apiDegraded: boolean): { status: Batch5UiStatus; msg: string } => {
      if (apiDegraded) {
        return {
          status: 'degraded',
          msg: `Analytics query engine degraded (${list.length} dashboards loaded).`,
        };
      }
      if (list.length === 0) {
        return {
          status: 'empty',
          msg: 'No executive analytics dashboards configured yet.',
        };
      }
      const hasDegraded = list.some((d) => d.status?.toUpperCase() === 'DEGRADED');
      if (hasDegraded) {
        return {
          status: 'degraded',
          msg: `One or more dashboards are in DEGRADED state across ${list.length} dashboards.`,
        };
      }
      return {
        status: 'active',
        msg: `${list.length} embedded analytics ${list.length === 1 ? 'dashboard' : 'dashboards'} active.`,
      };
    },
    []
  );

  const loadDashboards = useCallback(
    async (preserveSuccess = false) => {
      setUiStatus('loading');
      setErrorBanner(null);
      try {
        const res = await batch5Fetch<unknown>(ENDPOINT, auth, { method: 'GET' });
        const list = extractList<AnalyticsDashboardRecord>(res.data);
        setDashboards(list);
        setLastCorrelationId(res.correlationId);
        if (!preserveSuccess) {
          const next = evaluateDashboardStatus(list, res.degraded);
          setUiStatus(next.status);
          setStatusMessage(next.msg);
        }
      } catch (err) {
        if (err instanceof Batch5ApiError) {
          setLastCorrelationId(err.correlationId);
          setErrorBanner(`[${err.code}] ${err.message}`);
          setUiStatus(err.degraded ? 'degraded' : 'error');
          setStatusMessage(err.degraded ? 'Analytics service degraded.' : 'Failed to load dashboards.');
        } else {
          setErrorBanner('Unexpected error loading analytics dashboards.');
          setUiStatus('error');
          setStatusMessage('Failed to load dashboards.');
        }
      }
    },
    [auth, evaluateDashboardStatus]
  );

  useEffect(() => {
    void loadDashboards(false);
  }, [loadDashboards]);

  const handleCreate = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setSubmitting(true);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        dashboardKey: dashboardKey.trim(),
        title: title.trim(),
        cronSchedule: cronSchedule.trim(),
        widgetCount: Number(widgetCount),
        ttlMinutes: Number(ttlMinutes),
      };
      const res = await batch5Fetch<AnalyticsDashboardRecord>(ENDPOINT, auth, {
        method: 'POST',
        body: payload,
      });
      setLastCorrelationId(res.correlationId);
      setStatusMessage(`Created dashboard "${payload.title}" (${payload.dashboardKey}).`);
      await loadDashboards(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to create analytics dashboard.');
        setUiStatus('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AnalyticsDashboardRecord) => {
    setEditingId(item.id);
    setEditExpectedVersion(String(item.version ?? 0));
    setEditCronSchedule(item.cronSchedule);
    setEditStatus(item.status || 'ACTIVE');
  };

  const handleUpdate = async (e: FormEvent<HTMLFormElement>, id: string) => {
    e.preventDefault();
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        expectedVersion: Number(editExpectedVersion),
        cronSchedule: editCronSchedule.trim(),
        status: editStatus,
      };
      const res = await batch5Fetch<AnalyticsDashboardRecord>(
        `${ENDPOINT}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: payload,
        }
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated dashboard "${id}" schedule to "${payload.cronSchedule}" (${payload.status}).`);
      await loadDashboards(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to update analytics dashboard.');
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
      setStatusMessage(`Deleted dashboard "${id}".`);
      await loadDashboards(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to delete analytics dashboard.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r23-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-start justify-between gap-4 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r23-heading" className="text-xl font-semibold text-slate-900">
            R43-F23: R37 Embedded Analytics &amp; Executive Dashboards
          </h2>
          <p className="mt-1 text-sm text-slate-600">
            Configure executive KPI dashboards, scheduled refresh crons, widget counts, and cache TTLs.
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
            onClick={() => void loadDashboards(false)}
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
        aria-label="Create analytics dashboard"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-5"
      >
        <div className="md:col-span-5">
          <h3 className="text-sm font-semibold text-slate-800">Create Executive Dashboard</h3>
        </div>
        <div>
          <label htmlFor="r23-key" className="block text-xs font-medium text-slate-700">
            Dashboard Key
          </label>
          <input
            id="r23-key"
            type="text"
            required
            value={dashboardKey}
            onChange={(e) => setDashboardKey(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r23-title" className="block text-xs font-medium text-slate-700">
            Title
          </label>
          <input
            id="r23-title"
            type="text"
            required
            value={title}
            onChange={(e) => setTitle(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r23-cron" className="block text-xs font-medium text-slate-700">
            Cron Schedule
          </label>
          <input
            id="r23-cron"
            type="text"
            required
            value={cronSchedule}
            onChange={(e) => setCronSchedule(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r23-widgets" className="block text-xs font-medium text-slate-700">
            Widget Count
          </label>
          <input
            id="r23-widgets"
            type="number"
            min={1}
            required
            value={widgetCount}
            onChange={(e) => setWidgetCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r23-ttl" className="block text-xs font-medium text-slate-700">
            TTL (minutes)
          </label>
          <input
            id="r23-ttl"
            type="number"
            min={1}
            required
            value={ttlMinutes}
            onChange={(e) => setTtlMinutes(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-5 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-lg bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Dashboard'}
          </button>
        </div>
      </form>

      {uiStatus === 'loading' && dashboards.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading analytics dashboards...
        </div>
      ) : dashboards.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No analytics dashboards created yet. Add one above to schedule executive reporting.
        </div>
      ) : (
        <div className="overflow-x-auto rounded-lg border border-slate-200">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-4 py-3">Dashboard</th>
                <th scope="col" className="px-4 py-3">Cron / TTL</th>
                <th scope="col" className="px-4 py-3">Widgets</th>
                <th scope="col" className="px-4 py-3">Status</th>
                <th scope="col" className="px-4 py-3">Version</th>
                <th scope="col" className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-200 bg-white">
              {dashboards.map((dash) => {
                const isEditing = editingId === dash.id;
                const isDegraded = dash.status?.toUpperCase() === 'DEGRADED';
                return (
                  <tr key={dash.id} className={isDegraded ? 'bg-amber-50/40' : undefined}>
                    <td className="px-4 py-3">
                      <div className="font-medium text-slate-900">{dash.title}</div>
                      <div className="font-mono text-xs text-slate-500">{dash.dashboardKey}</div>
                    </td>
                    <td className="px-4 py-3">
                      <div className="font-mono text-xs text-slate-800">{dash.cronSchedule}</div>
                      <div className="text-xs text-slate-500">TTL: {dash.ttlMinutes}m</div>
                    </td>
                    <td className="px-4 py-3 text-slate-700">{dash.widgetCount}</td>
                    <td className="px-4 py-3">
                      <span
                        className={`inline-flex rounded-full px-2.5 py-0.5 text-xs font-semibold ${
                          isDegraded
                            ? 'bg-amber-100 text-amber-800'
                            : 'bg-emerald-100 text-emerald-800'
                        }`}
                      >
                        {dash.status || 'ACTIVE'}
                      </span>
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-600">v{dash.version ?? 0}</td>
                    <td className="px-4 py-3 text-right">
                      {isEditing ? (
                        <form
                          onSubmit={(e) => void handleUpdate(e, dash.id)}
                          aria-label={`Update dashboard ${dash.title}`}
                          className="flex flex-wrap items-center justify-end gap-2"
                        >
                          <label className="sr-only" htmlFor={`r23-ver-${dash.id}`}>Expected Version</label>
                          <input
                            id={`r23-ver-${dash.id}`}
                            type="number"
                            value={editExpectedVersion}
                            onChange={(e) => setEditExpectedVersion(e.target.value)}
                            title="Expected Version"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r23-cron-${dash.id}`}>Cron Schedule</label>
                          <input
                            id={`r23-cron-${dash.id}`}
                            type="text"
                            required
                            value={editCronSchedule}
                            onChange={(e) => setEditCronSchedule(e.target.value)}
                            title="Cron Schedule"
                            className="w-28 rounded border border-slate-300 px-2 py-1 font-mono text-xs"
                          />
                          <label className="sr-only" htmlFor={`r23-status-${dash.id}`}>Status</label>
                          <select
                            id={`r23-status-${dash.id}`}
                            value={editStatus}
                            onChange={(e) => setEditStatus(e.target.value)}
                            className="rounded border border-slate-300 px-2 py-1 text-xs"
                          >
                            {DASHBOARD_STATUSES.map((st) => (
                              <option key={st} value={st}>
                                {st}
                              </option>
                            ))}
                          </select>
                          <button
                            type="submit"
                            disabled={busyId === dash.id}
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
                            onClick={() => startEdit(dash)}
                            disabled={busyId === dash.id}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Update
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleDelete(dash.id)}
                            disabled={busyId === dash.id}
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

export default R23AnalyticsPanel;
