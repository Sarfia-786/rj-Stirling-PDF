import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch11AuthConfig,
  Batch11UiState,
  MetaScrubRecord,
  R53_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch11ApiError,
  metaScrubApi,
} from './batch11Api';

interface R53MetaScrubPanelProps {
  auth: Batch11AuthConfig;
}

const SCRUB_MODE_OPTIONS = ['STRICT_SANITIZE', 'METADATA_ONLY', 'ACTIVE_CONTENT_ONLY', 'AUDIT_REPORT_ONLY'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R53MetaScrubPanel({ auth }: R53MetaScrubPanelProps) {
  const [items, setItems] = useState<MetaScrubRecord[]>([]);
  const [uiState, setUiState] = useState<Batch11UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [profileName, setProfileName] = useState<string>('external-legal-release');
  const [scrubMode, setScrubMode] = useState<string>('STRICT_SANITIZE');
  const [stripXmp, setStripXmp] = useState<boolean>(true);
  const [stripJavascript, setStripJavascript] = useState<boolean>(true);
  const [stripEmbeddedFiles, setStripEmbeddedFiles] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editScrubMode, setEditScrubMode] = useState<string>('STRICT_SANITIZE');
  const [editStripJavascript, setEditStripJavascript] = useState<boolean>(true);
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await metaScrubApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Metadata scrub service responded in degraded mode; showing latest profiles.',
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
            err instanceof Error ? err.message : 'Failed to load metadata scrub profiles.',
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
    if (!profileName.trim()) {
      setErrorMessage('Profile name is required.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await metaScrubApi.create(auth, {
        profileName: profileName.trim(),
        scrubMode,
        stripXmp,
        stripJavascript,
        stripEmbeddedFiles,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created metadata scrub profile "${profileName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create metadata scrub profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: MetaScrubRecord) => {
    setEditingId(item.id);
    setEditScrubMode(item.scrubMode || 'STRICT_SANITIZE');
    setEditStripJavascript(Boolean(item.stripJavascript));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: MetaScrubRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await metaScrubApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        scrubMode: editScrubMode,
        stripJavascript: editStripJavascript,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated metadata scrub profile "${item.profileName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update metadata scrub profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: MetaScrubRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await metaScrubApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted metadata scrub profile "${item.profileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete metadata scrub profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r53-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r53-heading" className="text-lg font-semibold text-slate-900">
            R43-F53 — Metadata, XMP, JS &amp; Embedded-File Scrub
          </h2>
          <p className="font-mono text-xs text-slate-500">{R53_ENDPOINT}</p>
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
        aria-label="Create metadata scrub profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r53-profile-name" className="block text-xs font-semibold text-slate-700">
            Profile Name
          </label>
          <input
            id="r53-profile-name"
            type="text"
            required
            value={profileName}
            onChange={(e) => setProfileName(e.target.value)}
            placeholder="external-legal-release"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r53-scrub-mode" className="block text-xs font-semibold text-slate-700">
            Scrub Mode
          </label>
          <select
            id="r53-scrub-mode"
            value={scrubMode}
            onChange={(e) => setScrubMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SCRUB_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r53-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r53-status"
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

        <div className="flex flex-wrap items-center gap-4 pt-4">
          <label htmlFor="r53-strip-xmp" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r53-strip-xmp"
              type="checkbox"
              checked={stripXmp}
              onChange={(e) => setStripXmp(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strip XMP
          </label>
          <label htmlFor="r53-strip-js" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r53-strip-js"
              type="checkbox"
              checked={stripJavascript}
              onChange={(e) => setStripJavascript(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strip JS
          </label>
          <label htmlFor="r53-strip-embedded" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r53-strip-embedded"
              type="checkbox"
              checked={stripEmbeddedFiles}
              onChange={(e) => setStripEmbeddedFiles(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strip Embedded Files
          </label>
        </div>

        <div className="flex justify-end md:col-span-2">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Scrub Profile'}
          </button>
        </div>
      </form>

      <div aria-label="Metadata scrub profiles list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading metadata scrub profiles...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No metadata scrub profiles configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Profile Name</th>
                  <th scope="col" className="px-4 py-3">Scrub Mode</th>
                  <th scope="col" className="px-4 py-3">Targets</th>
                  <th scope="col" className="px-4 py-3">Status &amp; Ver</th>
                  <th scope="col" className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-200 bg-white">
                {items.map((item) => {
                  const isEditing = editingId === item.id;
                  const isBusy = busyId === item.id;
                  const targets = [
                    item.stripXmp ? 'XMP' : null,
                    item.stripJavascript ? 'JS' : null,
                    item.stripEmbeddedFiles ? 'Files' : null,
                  ]
                    .filter(Boolean)
                    .join(' · ');

                  return (
                    <tr key={item.id} className="hover:bg-slate-50">
                      <td className="px-4 py-3 font-medium text-slate-900">
                        <div>{item.profileName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r53-edit-mode-${item.id}`} className="sr-only">
                              Scrub mode
                            </label>
                            <select
                              id={`r53-edit-mode-${item.id}`}
                              value={editScrubMode}
                              onChange={(e) => setEditScrubMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {SCRUB_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.scrubMode}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <label htmlFor={`r53-edit-js-${item.id}`} className="inline-flex items-center gap-1.5 text-xs text-slate-700">
                            <input
                              id={`r53-edit-js-${item.id}`}
                              type="checkbox"
                              checked={editStripJavascript}
                              onChange={(e) => setEditStripJavascript(e.target.checked)}
                              className="h-3.5 w-3.5 rounded border-slate-300 text-indigo-600"
                            />
                            Strip JS
                          </label>
                        ) : (
                          <span className="font-mono text-xs text-slate-700">{targets || 'None'}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r53-edit-status-${item.id}`} className="sr-only">
                              Profile status
                            </label>
                            <select
                              id={`r53-edit-status-${item.id}`}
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
