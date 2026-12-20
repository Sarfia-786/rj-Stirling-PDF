import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch11AuthConfig,
  Batch11UiState,
  PdfDiffRecord,
  R51_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch11ApiError,
  pdfDiffApi,
} from './batch11Api';

interface R51PdfDiffPanelProps {
  auth: Batch11AuthConfig;
}

const DIFF_MODE_OPTIONS = ['HYBRID_PIXEL_STRUCTURAL', 'PIXEL_ONLY', 'STRUCTURAL_TREE', 'TEXT_SEMANTIC'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R51PdfDiffPanel({ auth }: R51PdfDiffPanelProps) {
  const [items, setItems] = useState<PdfDiffRecord[]>([]);
  const [uiState, setUiState] = useState<Batch11UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [jobName, setJobName] = useState<string>('msa-redline-compare-q4');
  const [diffMode, setDiffMode] = useState<string>('HYBRID_PIXEL_STRUCTURAL');
  const [renderDpi, setRenderDpi] = useState<string>('150');
  const [pixelThreshold, setPixelThreshold] = useState<string>('0.02');
  const [ignoreAnnotations, setIgnoreAnnotations] = useState<boolean>(false);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editDiffMode, setEditDiffMode] = useState<string>('HYBRID_PIXEL_STRUCTURAL');
  const [editRenderDpi, setEditRenderDpi] = useState<string>('150');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await pdfDiffApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'PDF diff comparator responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch11ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load PDF diff comparison jobs.',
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
    const parsedDpi = Number.parseInt(renderDpi, 10);
    const parsedThreshold = Number.parseFloat(pixelThreshold);

    if (!jobName.trim()) {
      setErrorMessage('Job name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 600) {
      setErrorMessage('Render DPI must be an integer between 72 and 600.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedThreshold) || parsedThreshold < 0 || parsedThreshold > 1) {
      setErrorMessage('Pixel threshold must be between 0 and 1.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pdfDiffApi.create(auth, {
        jobName: jobName.trim(),
        diffMode,
        renderDpi: parsedDpi,
        pixelThreshold: parsedThreshold,
        ignoreAnnotations,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created PDF diff job "${jobName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create PDF diff job.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PdfDiffRecord) => {
    setEditingId(item.id);
    setEditDiffMode(item.diffMode || 'HYBRID_PIXEL_STRUCTURAL');
    setEditRenderDpi(String(item.renderDpi ?? 150));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: PdfDiffRecord) => {
    const parsedDpi = Number.parseInt(editRenderDpi, 10);
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 600) {
      setErrorMessage('Render DPI must be an integer between 72 and 600.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pdfDiffApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        diffMode: editDiffMode,
        renderDpi: parsedDpi,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated PDF diff job "${item.jobName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update PDF diff job.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: PdfDiffRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pdfDiffApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted PDF diff job "${item.jobName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete PDF diff job.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r51-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r51-heading" className="text-lg font-semibold text-slate-900">
            R43-F51 — Pixel + Structural PDF Diff Comparator
          </h2>
          <p className="font-mono text-xs text-slate-500">{R51_ENDPOINT}</p>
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
        aria-label="Create PDF diff comparison job"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r51-job-name" className="block text-xs font-semibold text-slate-700">
            Job Name
          </label>
          <input
            id="r51-job-name"
            type="text"
            required
            value={jobName}
            onChange={(e) => setJobName(e.target.value)}
            placeholder="msa-redline-compare-q4"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r51-diff-mode" className="block text-xs font-semibold text-slate-700">
            Diff Mode
          </label>
          <select
            id="r51-diff-mode"
            value={diffMode}
            onChange={(e) => setDiffMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {DIFF_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r51-render-dpi" className="block text-xs font-semibold text-slate-700">
            Render DPI (72–600)
          </label>
          <input
            id="r51-render-dpi"
            type="number"
            min={72}
            max={600}
            required
            value={renderDpi}
            onChange={(e) => setRenderDpi(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r51-pixel-threshold" className="block text-xs font-semibold text-slate-700">
            Pixel Threshold (0.00–1.00)
          </label>
          <input
            id="r51-pixel-threshold"
            type="number"
            step="0.01"
            min={0}
            max={1}
            required
            value={pixelThreshold}
            onChange={(e) => setPixelThreshold(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r51-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r51-status"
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
          <label htmlFor="r51-ignore-annotations" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r51-ignore-annotations"
              type="checkbox"
              checked={ignoreAnnotations}
              onChange={(e) => setIgnoreAnnotations(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Ignore Annotations
          </label>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Diff Job'}
          </button>
        </div>
      </form>

      <div aria-label="PDF diff comparison jobs list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading PDF diff comparison jobs...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No PDF diff comparison jobs configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Job Name</th>
                  <th scope="col" className="px-4 py-3">Diff Mode</th>
                  <th scope="col" className="px-4 py-3">DPI</th>
                  <th scope="col" className="px-4 py-3">Threshold</th>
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
                            <label htmlFor={`r51-edit-mode-${item.id}`} className="sr-only">
                              Diff mode
                            </label>
                            <select
                              id={`r51-edit-mode-${item.id}`}
                              value={editDiffMode}
                              onChange={(e) => setEditDiffMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {DIFF_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.diffMode}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r51-edit-dpi-${item.id}`} className="sr-only">
                              Render DPI
                            </label>
                            <input
                              id={`r51-edit-dpi-${item.id}`}
                              type="number"
                              min={72}
                              max={600}
                              value={editRenderDpi}
                              onChange={(e) => setEditRenderDpi(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.renderDpi} dpi</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.pixelThreshold}
                        {item.ignoreAnnotations ? ' · no-annot' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r51-edit-status-${item.id}`} className="sr-only">
                              Job status
                            </label>
                            <select
                              id={`r51-edit-status-${item.id}`}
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
