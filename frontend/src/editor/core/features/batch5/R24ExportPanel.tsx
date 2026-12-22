import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch5Fetch,
  Batch5ApiError,
  extractList,
  getUiStatusBadgeClasses,
  type Batch5AuthConfig,
  type Batch5UiStatus,
} from './batch5Api';

const ENDPOINT = '/api/v2/rj_stirling_pdf/r01-deterministic-pdf-branded-report-export';

export interface BrandedExportJob {
  id: string;
  templateName: string;
  exportFormat: string;
  brandProfile: string;
  astContent: string;
  status: string;
  pageCount: number;
  version: number;
  updatedAt?: string;
}

interface R24ExportPanelProps {
  auth: Batch5AuthConfig;
}

const EXPORT_FORMATS = ['PDF', 'PDF_A', 'HTML', 'DOCX'] as const;
const EXPORT_STATUSES = ['QUEUED', 'RENDERING', 'COMPLETED', 'FAILED', 'DEGRADED'] as const;

export function R24ExportPanel({ auth }: R24ExportPanelProps) {
  const [jobs, setJobs] = useState<BrandedExportJob[]>([]);
  const [uiStatus, setUiStatus] = useState<Batch5UiStatus>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading branded report export jobs...');
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [templateName, setTemplateName] = useState<string>('quarterly-exec-summary');
  const [exportFormat, setExportFormat] = useState<string>('PDF');
  const [brandProfile, setBrandProfile] = useState<string>('enterprise-default');
  const [astContent, setAstContent] = useState<string>('{"type":"doc","children":[{"type":"heading","text":"Q4 Report"}]}');
  const [submitting, setSubmitting] = useState<boolean>(false);

  // PATCH /{id}/status form state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editExpectedVersion, setEditExpectedVersion] = useState<string>('0');
  const [editNextStatus, setEditNextStatus] = useState<string>('COMPLETED');
  const [editPageCount, setEditPageCount] = useState<string>('12');

  const evaluateJobsStatus = useCallback(
    (list: BrandedExportJob[], apiDegraded: boolean): { status: Batch5UiStatus; msg: string } => {
      if (apiDegraded) {
        return {
          status: 'degraded',
          msg: `PDF render pipeline degraded (${list.length} export jobs loaded).`,
        };
      }
      if (list.length === 0) {
        return {
          status: 'empty',
          msg: 'No deterministic PDF or branded report exports queued yet.',
        };
      }
      const hasDegradedOrFailed = list.some(
        (j) => j.status?.toUpperCase() === 'DEGRADED' || j.status?.toUpperCase() === 'FAILED'
      );
      if (hasDegradedOrFailed) {
        return {
          status: 'degraded',
          msg: `One or more export jobs are FAILED or DEGRADED across ${list.length} jobs.`,
        };
      }
      return {
        status: 'active',
        msg: `${list.length} deterministic export ${list.length === 1 ? 'job' : 'jobs'} tracked.`,
      };
    },
    []
  );

  const loadJobs = useCallback(
    async (preserveSuccess = false) => {
      setUiStatus('loading');
      setErrorBanner(null);
      try {
        const res = await batch5Fetch<unknown>(ENDPOINT, auth, { method: 'GET' });
        const list = extractList<BrandedExportJob>(res.data);
        setJobs(list);
        setLastCorrelationId(res.correlationId);
        if (!preserveSuccess) {
          const next = evaluateJobsStatus(list, res.degraded);
          setUiStatus(next.status);
          setStatusMessage(next.msg);
        }
      } catch (err) {
        if (err instanceof Batch5ApiError) {
          setLastCorrelationId(err.correlationId);
          setErrorBanner(`[${err.code}] ${err.message}`);
          setUiStatus(err.degraded ? 'degraded' : 'error');
          setStatusMessage(err.degraded ? 'Export service degraded.' : 'Failed to load export jobs.');
        } else {
          setErrorBanner('Unexpected error loading export jobs.');
          setUiStatus('error');
          setStatusMessage('Failed to load export jobs.');
        }
      }
    },
    [auth, evaluateJobsStatus]
  );

  useEffect(() => {
    void loadJobs(false);
  }, [loadJobs]);

  const handleCreate = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setSubmitting(true);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        templateName: templateName.trim(),
        exportFormat: exportFormat.trim(),
        brandProfile: brandProfile.trim(),
        astContent: astContent.trim(),
      };
      const res = await batch5Fetch<BrandedExportJob>(ENDPOINT, auth, {
        method: 'POST',
        body: payload,
      });
      setLastCorrelationId(res.correlationId);
      setStatusMessage(
        `Submitted deterministic ${payload.exportFormat} export for template "${payload.templateName}".`
      );
      await loadJobs(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to create export job.');
        setUiStatus('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startStatusEdit = (job: BrandedExportJob) => {
    setEditingId(job.id);
    setEditExpectedVersion(String(job.version ?? 0));
    setEditNextStatus(job.status || 'COMPLETED');
    setEditPageCount(String(job.pageCount ?? 1));
  };

  const handleUpdateStatus = async (e: FormEvent<HTMLFormElement>, id: string) => {
    e.preventDefault();
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        expectedVersion: Number(editExpectedVersion),
        nextStatus: editNextStatus,
        pageCount: Number(editPageCount),
      };
      const res = await batch5Fetch<BrandedExportJob>(
        `${ENDPOINT}/${encodeURIComponent(id)}/status`,
        auth,
        {
          method: 'PATCH',
          body: payload,
        }
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(
        `Transitioned export job "${id}" to ${payload.nextStatus} (${payload.pageCount} pages).`
      );
      await loadJobs(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to update export job status.');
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
      setStatusMessage(`Deleted export job "${id}".`);
      await loadJobs(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to delete export job.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r24-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-start justify-between gap-4 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r24-heading" className="text-xl font-semibold text-slate-900">
            R43-F24: R01 Deterministic PDF &amp; Branded Report Export
          </h2>
          <p className="mt-1 text-sm text-slate-600">
            Submit deterministic AST-to-PDF branded exports, advance job lifecycle status, and track page counts.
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
            onClick={() => void loadJobs(false)}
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
        aria-label="Create deterministic PDF export job"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div className="md:col-span-3">
          <h3 className="text-sm font-semibold text-slate-800">Queue Branded Report Export</h3>
        </div>
        <div>
          <label htmlFor="r24-template" className="block text-xs font-medium text-slate-700">
            Template Name
          </label>
          <input
            id="r24-template"
            type="text"
            required
            value={templateName}
            onChange={(e) => setTemplateName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r24-format" className="block text-xs font-medium text-slate-700">
            Export Format
          </label>
          <select
            id="r24-format"
            value={exportFormat}
            onChange={(e) => setExportFormat(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          >
            {EXPORT_FORMATS.map((fmt) => (
              <option key={fmt} value={fmt}>
                {fmt}
              </option>
            ))}
          </select>
        </div>
        <div>
          <label htmlFor="r24-brand" className="block text-xs font-medium text-slate-700">
            Brand Profile
          </label>
          <input
            id="r24-brand"
            type="text"
            required
            value={brandProfile}
            onChange={(e) => setBrandProfile(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-3">
          <label htmlFor="r24-ast" className="block text-xs font-medium text-slate-700">
            AST Content (JSON / Deterministic Markup)
          </label>
          <textarea
            id="r24-ast"
            rows={2}
            required
            value={astContent}
            onChange={(e) => setAstContent(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>
        <div className="md:col-span-3 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-lg bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Submitting...' : 'Create Export Job'}
          </button>
        </div>
      </form>

      {uiStatus === 'loading' && jobs.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading export jobs...
        </div>
      ) : jobs.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No export jobs found. Queue a branded PDF report above.
        </div>
      ) : (
        <div className="overflow-x-auto rounded-lg border border-slate-200">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-4 py-3">Template / Brand</th>
                <th scope="col" className="px-4 py-3">Format</th>
                <th scope="col" className="px-4 py-3">Status &amp; Pages</th>
                <th scope="col" className="px-4 py-3">Version</th>
                <th scope="col" className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-200 bg-white">
              {jobs.map((job) => {
                const isEditing = editingId === job.id;
                const upperStatus = (job.status || 'QUEUED').toUpperCase();
                const isProblem = upperStatus === 'FAILED' || upperStatus === 'DEGRADED';
                return (
                  <tr key={job.id} className={isProblem ? 'bg-amber-50/40' : undefined}>
                    <td className="px-4 py-3">
                      <div className="font-medium text-slate-900">{job.templateName}</div>
                      <div className="text-xs text-slate-500">Brand: {job.brandProfile}</div>
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">{job.exportFormat}</td>
                    <td className="px-4 py-3">
                      <span
                        className={`inline-flex rounded-full px-2.5 py-0.5 text-xs font-semibold ${
                          isProblem
                            ? 'bg-amber-100 text-amber-800'
                            : upperStatus === 'COMPLETED'
                              ? 'bg-emerald-100 text-emerald-800'
                              : 'bg-blue-100 text-blue-800'
                        }`}
                      >
                        {upperStatus}
                      </span>
                      <span className="ml-2 text-xs text-slate-600">{job.pageCount ?? 0} pages</span>
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-600">v{job.version ?? 0}</td>
                    <td className="px-4 py-3 text-right">
                      {isEditing ? (
                        <form
                          onSubmit={(e) => void handleUpdateStatus(e, job.id)}
                          aria-label={`Update status for export ${job.templateName}`}
                          className="flex flex-wrap items-center justify-end gap-2"
                        >
                          <label className="sr-only" htmlFor={`r24-ver-${job.id}`}>Expected Version</label>
                          <input
                            id={`r24-ver-${job.id}`}
                            type="number"
                            value={editExpectedVersion}
                            onChange={(e) => setEditExpectedVersion(e.target.value)}
                            title="Expected Version"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r24-status-${job.id}`}>Next Status</label>
                          <select
                            id={`r24-status-${job.id}`}
                            value={editNextStatus}
                            onChange={(e) => setEditNextStatus(e.target.value)}
                            className="rounded border border-slate-300 px-2 py-1 text-xs"
                          >
                            {EXPORT_STATUSES.map((st) => (
                              <option key={st} value={st}>
                                {st}
                              </option>
                            ))}
                          </select>
                          <label className="sr-only" htmlFor={`r24-pages-${job.id}`}>Page Count</label>
                          <input
                            id={`r24-pages-${job.id}`}
                            type="number"
                            min={0}
                            value={editPageCount}
                            onChange={(e) => setEditPageCount(e.target.value)}
                            title="Page Count"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <button
                            type="submit"
                            disabled={busyId === job.id}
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
                            onClick={() => startStatusEdit(job)}
                            disabled={busyId === job.id}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Update Status
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleDelete(job.id)}
                            disabled={busyId === job.id}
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

export default R24ExportPanel;
