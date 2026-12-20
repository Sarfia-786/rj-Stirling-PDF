import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch12AuthConfig,
  Batch12UiState,
  R58_ENDPOINT,
  TocBookmarkRecord,
  getUiStateBadgeClasses,
  isBatch12ApiError,
  tocBookmarkApi,
} from './batch12Api';

interface R58TocBookmarkPanelProps {
  auth: Batch12AuthConfig;
}

const HEADING_MODE_OPTIONS = [
  'FONT_WEIGHT_HEURISTIC',
  'STYLE_OUTLINE',
  'REGEX_NUMBERED',
  'HYBRID_LAYOUT',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R58TocBookmarkPanel({ auth }: R58TocBookmarkPanelProps) {
  const [items, setItems] = useState<TocBookmarkRecord[]>([]);
  const [uiState, setUiState] = useState<Batch12UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [profileName, setProfileName] = useState<string>('board-pack-toc-standard');
  const [headingDetectionMode, setHeadingDetectionMode] = useState<string>('FONT_WEIGHT_HEURISTIC');
  const [maxDepth, setMaxDepth] = useState<string>('3');
  const [includePageNumbers, setIncludePageNumbers] = useState<boolean>(true);
  const [generateHeaderFooter, setGenerateHeaderFooter] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editMode, setEditMode] = useState<string>('FONT_WEIGHT_HEURISTIC');
  const [editMaxDepth, setEditMaxDepth] = useState<string>('3');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await tocBookmarkApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'TOC & auto-bookmark service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch12ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load TOC & bookmark profiles.',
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
    const parsedDepth = Number.parseInt(maxDepth, 10);

    if (!profileName.trim()) {
      setErrorMessage('Profile name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDepth) || parsedDepth < 1 || parsedDepth > 6) {
      setErrorMessage('Max heading depth must be an integer between 1 and 6.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await tocBookmarkApi.create(auth, {
        profileName: profileName.trim(),
        headingDetectionMode,
        maxDepth: parsedDepth,
        includePageNumbers,
        generateHeaderFooter,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created TOC/bookmark profile "${profileName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create TOC/bookmark profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: TocBookmarkRecord) => {
    setEditingId(item.id);
    setEditMode(item.headingDetectionMode || 'FONT_WEIGHT_HEURISTIC');
    setEditMaxDepth(String(item.maxDepth ?? 3));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: TocBookmarkRecord) => {
    const parsedDepth = Number.parseInt(editMaxDepth, 10);
    if (!Number.isFinite(parsedDepth) || parsedDepth < 1 || parsedDepth > 6) {
      setErrorMessage('Max heading depth must be an integer between 1 and 6.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await tocBookmarkApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        headingDetectionMode: editMode,
        maxDepth: parsedDepth,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated TOC/bookmark profile "${item.profileName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update TOC/bookmark profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: TocBookmarkRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await tocBookmarkApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted TOC/bookmark profile "${item.profileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete TOC/bookmark profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r58-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r58-heading" className="text-lg font-semibold text-slate-900">
            R43-F58 — Header/Footer, TOC &amp; Auto-Bookmark
          </h2>
          <p className="font-mono text-xs text-slate-500">{R58_ENDPOINT}</p>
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
        aria-label="Create TOC and auto-bookmark profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r58-profile-name" className="block text-xs font-semibold text-slate-700">
            Profile Name
          </label>
          <input
            id="r58-profile-name"
            type="text"
            required
            value={profileName}
            onChange={(e) => setProfileName(e.target.value)}
            placeholder="board-pack-toc-standard"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r58-heading-mode" className="block text-xs font-semibold text-slate-700">
            Heading Detection Mode
          </label>
          <select
            id="r58-heading-mode"
            value={headingDetectionMode}
            onChange={(e) => setHeadingDetectionMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {HEADING_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r58-max-depth" className="block text-xs font-semibold text-slate-700">
            Max Heading Depth (1–6)
          </label>
          <input
            id="r58-max-depth"
            type="number"
            min={1}
            max={6}
            required
            value={maxDepth}
            onChange={(e) => setMaxDepth(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r58-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r58-status"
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
          <label htmlFor="r58-page-numbers" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r58-page-numbers"
              type="checkbox"
              checked={includePageNumbers}
              onChange={(e) => setIncludePageNumbers(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Include Page Numbers
          </label>

          <label htmlFor="r58-header-footer" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r58-header-footer"
              type="checkbox"
              checked={generateHeaderFooter}
              onChange={(e) => setGenerateHeaderFooter(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Generate Header/Footer
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Profile'}
          </button>
        </div>
      </form>

      <div aria-label="TOC and auto-bookmark profiles list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading TOC &amp; auto-bookmark profiles...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No TOC or auto-bookmark profiles configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Profile Name</th>
                  <th scope="col" className="px-4 py-3">Detection Mode</th>
                  <th scope="col" className="px-4 py-3">Max Depth</th>
                  <th scope="col" className="px-4 py-3">Options</th>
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
                        <div>{item.profileName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r58-edit-mode-${item.id}`} className="sr-only">
                              Heading detection mode
                            </label>
                            <select
                              id={`r58-edit-mode-${item.id}`}
                              value={editMode}
                              onChange={(e) => setEditMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {HEADING_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.headingDetectionMode}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r58-edit-depth-${item.id}`} className="sr-only">
                              Max heading depth
                            </label>
                            <input
                              id={`r58-edit-depth-${item.id}`}
                              type="number"
                              min={1}
                              max={6}
                              value={editMaxDepth}
                              onChange={(e) => setEditMaxDepth(e.target.value)}
                              className="w-16 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">H1–H{item.maxDepth}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.includePageNumbers ? 'page-nums' : 'no-nums'}
                        {item.generateHeaderFooter ? ' · hdr/ftr' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r58-edit-status-${item.id}`} className="sr-only">
                              Profile status
                            </label>
                            <select
                              id={`r58-edit-status-${item.id}`}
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
