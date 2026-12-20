import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch9AuthConfig,
  Batch9UiState,
  R41_ENDPOINT,
  StreamRasterRedactRecord,
  getUiStateBadgeClasses,
  isBatch9ApiError,
  streamRasterRedactApi,
} from './batch9Api';

interface R41StreamRasterRedactPanelProps {
  auth: Batch9AuthConfig;
}

const REDACTION_MODE_OPTIONS = ['STREAM_AND_RASTER', 'STREAM_ONLY', 'FULL_PAGE_RASTER'];
const STATUS_OPTIONS = ['PENDING', 'PROCESSING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R41StreamRasterRedactPanel({ auth }: R41StreamRasterRedactPanelProps) {
  const [items, setItems] = useState<StreamRasterRedactRecord[]>([]);
  const [uiState, setUiState] = useState<Batch9UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [documentId, setDocumentId] = useState<string>('doc-legal-001');
  const [redactionMode, setRedactionMode] = useState<string>('STREAM_AND_RASTER');
  const [rasterDpi, setRasterDpi] = useState<string>('300');
  const [stripMetadata, setStripMetadata] = useState<boolean>(true);
  const [verifyZeroLeaks, setVerifyZeroLeaks] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editRedactionMode, setEditRedactionMode] = useState<string>('STREAM_AND_RASTER');
  const [editRasterDpi, setEditRasterDpi] = useState<string>('300');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await streamRasterRedactApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Stream+Raster redact service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch9ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load stream+raster redaction jobs.',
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
    const parsedDpi = Number.parseInt(rasterDpi, 10);

    if (!documentId.trim()) {
      setErrorMessage('Document ID is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('Raster DPI must be an integer between 72 and 1200.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await streamRasterRedactApi.create(auth, {
        documentId: documentId.trim(),
        redactionMode,
        rasterDpi: parsedDpi,
        stripMetadata,
        verifyZeroLeaks,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created irreversible stream+raster redaction job for document "${documentId.trim()}".`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create stream+raster redaction job.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: StreamRasterRedactRecord) => {
    setEditingId(item.id);
    setEditRedactionMode(item.redactionMode || 'STREAM_AND_RASTER');
    setEditRasterDpi(String(item.rasterDpi ?? 300));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: StreamRasterRedactRecord) => {
    const parsedDpi = Number.parseInt(editRasterDpi, 10);
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('Raster DPI must be an integer between 72 and 1200.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await streamRasterRedactApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        redactionMode: editRedactionMode,
        rasterDpi: parsedDpi,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated redaction job "${item.documentId}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update redaction job.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: StreamRasterRedactRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await streamRasterRedactApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted redaction job "${item.documentId}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete redaction job.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r41-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r41-heading" className="text-lg font-semibold text-slate-900">
            R43-F41 — Irreversible Stream+Raster Redact
          </h2>
          <p className="font-mono text-xs text-slate-500">{R41_ENDPOINT}</p>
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
        aria-label="Create stream and raster redaction job"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r41-document-id" className="block text-xs font-semibold text-slate-700">
            Document ID
          </label>
          <input
            id="r41-document-id"
            type="text"
            required
            value={documentId}
            onChange={(e) => setDocumentId(e.target.value)}
            placeholder="doc-legal-001"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r41-redaction-mode" className="block text-xs font-semibold text-slate-700">
            Redaction Mode
          </label>
          <select
            id="r41-redaction-mode"
            value={redactionMode}
            onChange={(e) => setRedactionMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {REDACTION_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r41-raster-dpi" className="block text-xs font-semibold text-slate-700">
            Raster DPI (72–1200)
          </label>
          <input
            id="r41-raster-dpi"
            type="number"
            min={72}
            max={1200}
            required
            value={rasterDpi}
            onChange={(e) => setRasterDpi(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r41-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r41-status"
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
          <label htmlFor="r41-strip-metadata" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r41-strip-metadata"
              type="checkbox"
              checked={stripMetadata}
              onChange={(e) => setStripMetadata(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strip XMP/Info Metadata
          </label>
          <label htmlFor="r41-verify-zero-leaks" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r41-verify-zero-leaks"
              type="checkbox"
              checked={verifyZeroLeaks}
              onChange={(e) => setVerifyZeroLeaks(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Verify Zero Stream Leaks
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Redaction Job'}
          </button>
        </div>
      </form>

      <div aria-label="Stream and raster redaction jobs list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading stream+raster redaction jobs...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No stream+raster redaction jobs configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Document ID</th>
                  <th scope="col" className="px-4 py-3">Mode</th>
                  <th scope="col" className="px-4 py-3">Raster DPI</th>
                  <th scope="col" className="px-4 py-3">Safeguards</th>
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
                        <div>{item.documentId}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r41-edit-mode-${item.id}`} className="sr-only">
                              Redaction mode
                            </label>
                            <select
                              id={`r41-edit-mode-${item.id}`}
                              value={editRedactionMode}
                              onChange={(e) => setEditRedactionMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {REDACTION_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.redactionMode}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r41-edit-dpi-${item.id}`} className="sr-only">
                              Raster DPI
                            </label>
                            <input
                              id={`r41-edit-dpi-${item.id}`}
                              type="number"
                              min={72}
                              max={1200}
                              value={editRasterDpi}
                              onChange={(e) => setEditRasterDpi(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.rasterDpi} dpi
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.stripMetadata ? 'Strip meta' : 'Keep meta'}
                        {' · '}
                        {item.verifyZeroLeaks ? 'Zero-leak verified' : 'Unverified'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r41-edit-status-${item.id}`} className="sr-only">
                              Redaction job status
                            </label>
                            <select
                              id={`r41-edit-status-${item.id}`}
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
