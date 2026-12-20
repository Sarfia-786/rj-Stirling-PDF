import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch11AuthConfig,
  Batch11UiState,
  R52_ENDPOINT,
  WatchDaemonRecord,
  getUiStateBadgeClasses,
  isBatch11ApiError,
  watchDaemonApi,
} from './batch11Api';

interface R52WatchDaemonPanelProps {
  auth: Batch11AuthConfig;
}

const SOURCE_TYPE_OPTIONS = ['LOCAL_FOLDER', 'S3_BUCKET', 'CLOUDFLARE_R2', 'GCS_BUCKET'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'PAUSED', 'DEGRADED', 'ARCHIVED'];

export default function R52WatchDaemonPanel({ auth }: R52WatchDaemonPanelProps) {
  const [items, setItems] = useState<WatchDaemonRecord[]>([]);
  const [uiState, setUiState] = useState<Batch11UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [watchName, setWatchName] = useState<string>('invoices-s3-ingest');
  const [sourceType, setSourceType] = useState<string>('S3_BUCKET');
  const [sourceUri, setSourceUri] = useState<string>('s3://stirling-ingest/incoming/');
  const [pollIntervalSeconds, setPollIntervalSeconds] = useState<string>('30');
  const [maxConcurrency, setMaxConcurrency] = useState<string>('4');
  const [deleteAfterProcess, setDeleteAfterProcess] = useState<boolean>(false);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editPollInterval, setEditPollInterval] = useState<string>('30');
  const [editMaxConcurrency, setEditMaxConcurrency] = useState<string>('4');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await watchDaemonApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Watch daemon service responded in degraded mode; showing latest watchers.',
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
            err instanceof Error ? err.message : 'Failed to load watch daemon configurations.',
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
    const parsedPoll = Number.parseInt(pollIntervalSeconds, 10);
    const parsedConcurrency = Number.parseInt(maxConcurrency, 10);

    if (!watchName.trim()) {
      setErrorMessage('Watch name is required.');
      setUiState('error');
      return;
    }
    if (!sourceUri.trim()) {
      setErrorMessage('Source URI is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedPoll) || parsedPoll < 5 || parsedPoll > 3600) {
      setErrorMessage('Poll interval must be an integer between 5 and 3600 seconds.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedConcurrency) || parsedConcurrency < 1 || parsedConcurrency > 64) {
      setErrorMessage('Max concurrency must be an integer between 1 and 64.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await watchDaemonApi.create(auth, {
        watchName: watchName.trim(),
        sourceType,
        sourceUri: sourceUri.trim(),
        pollIntervalSeconds: parsedPoll,
        maxConcurrency: parsedConcurrency,
        deleteAfterProcess,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created watch daemon "${watchName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create watch daemon.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: WatchDaemonRecord) => {
    setEditingId(item.id);
    setEditPollInterval(String(item.pollIntervalSeconds ?? 30));
    setEditMaxConcurrency(String(item.maxConcurrency ?? 4));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: WatchDaemonRecord) => {
    const parsedPoll = Number.parseInt(editPollInterval, 10);
    const parsedConcurrency = Number.parseInt(editMaxConcurrency, 10);
    if (!Number.isFinite(parsedPoll) || parsedPoll < 5 || parsedPoll > 3600) {
      setErrorMessage('Poll interval must be an integer between 5 and 3600 seconds.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedConcurrency) || parsedConcurrency < 1 || parsedConcurrency > 64) {
      setErrorMessage('Max concurrency must be an integer between 1 and 64.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await watchDaemonApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        pollIntervalSeconds: parsedPoll,
        maxConcurrency: parsedConcurrency,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated watch daemon "${item.watchName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update watch daemon.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: WatchDaemonRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await watchDaemonApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted watch daemon "${item.watchName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete watch daemon.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r52-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r52-heading" className="text-lg font-semibold text-slate-900">
            R43-F52 — Watched-Folder &amp; S3/R2 Batch Daemon
          </h2>
          <p className="font-mono text-xs text-slate-500">{R52_ENDPOINT}</p>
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
        aria-label="Create watch daemon configuration"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r52-watch-name" className="block text-xs font-semibold text-slate-700">
            Watch Name
          </label>
          <input
            id="r52-watch-name"
            type="text"
            required
            value={watchName}
            onChange={(e) => setWatchName(e.target.value)}
            placeholder="invoices-s3-ingest"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r52-source-type" className="block text-xs font-semibold text-slate-700">
            Source Type
          </label>
          <select
            id="r52-source-type"
            value={sourceType}
            onChange={(e) => setSourceType(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SOURCE_TYPE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r52-source-uri" className="block text-xs font-semibold text-slate-700">
            Source URI
          </label>
          <input
            id="r52-source-uri"
            type="text"
            required
            value={sourceUri}
            onChange={(e) => setSourceUri(e.target.value)}
            placeholder="s3://stirling-ingest/incoming/"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r52-poll-interval" className="block text-xs font-semibold text-slate-700">
            Poll Interval Seconds (5–3600)
          </label>
          <input
            id="r52-poll-interval"
            type="number"
            min={5}
            max={3600}
            required
            value={pollIntervalSeconds}
            onChange={(e) => setPollIntervalSeconds(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r52-concurrency" className="block text-xs font-semibold text-slate-700">
            Max Concurrency (1–64)
          </label>
          <input
            id="r52-concurrency"
            type="number"
            min={1}
            max={64}
            required
            value={maxConcurrency}
            onChange={(e) => setMaxConcurrency(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r52-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r52-status"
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
          <label htmlFor="r52-delete-after" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r52-delete-after"
              type="checkbox"
              checked={deleteAfterProcess}
              onChange={(e) => setDeleteAfterProcess(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Delete After Process
          </label>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Watcher'}
          </button>
        </div>
      </form>

      <div aria-label="Watch daemon configurations list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading watch daemon configurations...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No watch daemon configurations found. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Watch Name</th>
                  <th scope="col" className="px-4 py-3">Source</th>
                  <th scope="col" className="px-4 py-3">Poll (s)</th>
                  <th scope="col" className="px-4 py-3">Concurrency</th>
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
                        <div>{item.watchName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        <div className="font-semibold text-slate-800">{item.sourceType}</div>
                        <div className="font-mono text-slate-500">{item.sourceUri}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r52-edit-poll-${item.id}`} className="sr-only">
                              Poll interval seconds
                            </label>
                            <input
                              id={`r52-edit-poll-${item.id}`}
                              type="number"
                              min={5}
                              max={3600}
                              value={editPollInterval}
                              onChange={(e) => setEditPollInterval(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.pollIntervalSeconds}s</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r52-edit-conc-${item.id}`} className="sr-only">
                              Max concurrency
                            </label>
                            <input
                              id={`r52-edit-conc-${item.id}`}
                              type="number"
                              min={1}
                              max={64}
                              value={editMaxConcurrency}
                              onChange={(e) => setEditMaxConcurrency(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.maxConcurrency}x{item.deleteAfterProcess ? ' · del' : ''}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r52-edit-status-${item.id}`} className="sr-only">
                              Watcher status
                            </label>
                            <select
                              id={`r52-edit-status-${item.id}`}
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
