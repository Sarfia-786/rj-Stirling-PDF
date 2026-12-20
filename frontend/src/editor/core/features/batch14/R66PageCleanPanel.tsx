import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch14AuthConfig,
  Batch14UiState,
  Batch14UsageMetrics,
  PageCleanRecord,
  R66_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch14ApiError,
  pageCleanApi,
} from './batch14Api';

interface R66PageCleanPanelProps {
  auth: Batch14AuthConfig;
}

const CLEANUP_MODE_OPTIONS = [
  'BLANK_SKEW_AND_DUPE',
  'BLANK_PAGES_ONLY',
  'DESKEW_AUTO_ANGLE',
  'PERCEPTUAL_DUPE_FILTER',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R66PageCleanPanel({ auth }: R66PageCleanPanelProps) {
  const [items, setItems] = useState<PageCleanRecord[]>([]);
  const [usage, setUsage] = useState<Batch14UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch14UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [profileName, setProfileName] = useState<string>('scan-intake-cleaner');
  const [cleanupMode, setCleanupMode] = useState<string>('BLANK_SKEW_AND_DUPE');
  const [blankThresholdPercent, setBlankThresholdPercent] = useState<string>('99');
  const [deskewMaxDegrees, setDeskewMaxDegrees] = useState<string>('15');
  const [removeDuplicatePages, setRemoveDuplicatePages] = useState<boolean>(true);
  const [preserveBookmarks, setPreserveBookmarks] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editCleanupMode, setEditCleanupMode] = useState<string>('BLANK_SKEW_AND_DUPE');
  const [editBlankThresholdPercent, setEditBlankThresholdPercent] = useState<string>('99');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await pageCleanApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Page cleaner service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch14ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load page cleaner profiles.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await pageCleanApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      }
    }
  }, [auth]);

  useEffect(() => {
    void loadRecords();
  }, [loadRecords]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const parsedThreshold = Number.parseFloat(blankThresholdPercent);
    const parsedSkew = Number.parseFloat(deskewMaxDegrees);

    if (!profileName.trim()) {
      setErrorMessage('Profile name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedThreshold) || parsedThreshold < 50 || parsedThreshold > 100) {
      setErrorMessage('Blank threshold percent must be between 50 and 100.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedSkew) || parsedSkew < 1 || parsedSkew > 45) {
      setErrorMessage('Deskew max degrees must be between 1 and 45.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pageCleanApi.create(auth, {
        profileName: profileName.trim(),
        cleanupMode,
        blankThresholdPercent: parsedThreshold,
        deskewMaxDegrees: parsedSkew,
        removeDuplicatePages,
        preserveBookmarks,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created page cleaner profile "${profileName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create page cleaner profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PageCleanRecord) => {
    setEditingId(item.id);
    setEditCleanupMode(item.cleanupMode || 'BLANK_SKEW_AND_DUPE');
    setEditBlankThresholdPercent(String(item.blankThresholdPercent ?? 99));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: PageCleanRecord) => {
    const parsedThreshold = Number.parseFloat(editBlankThresholdPercent);
    if (!Number.isFinite(parsedThreshold) || parsedThreshold < 50 || parsedThreshold > 100) {
      setErrorMessage('Blank threshold percent must be between 50 and 100.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pageCleanApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        cleanupMode: editCleanupMode,
        blankThresholdPercent: parsedThreshold,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated page cleaner profile "${item.profileName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update page cleaner profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: PageCleanRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await pageCleanApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted page cleaner profile "${item.profileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete page cleaner profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r66-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r66-heading" className="text-lg font-semibold text-slate-900">
            R43-F66 — Multi-Page Blank, Skew &amp; Dupe Cleaner
          </h2>
          <p className="font-mono text-xs text-slate-500">{R66_ENDPOINT}</p>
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
            onClick={() => void loadUsage()}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50"
          >
            Usage
          </button>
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
          className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800"
        >
          <p className="font-medium">{errorMessage}</p>
          {correlationId && (
            <p className="mt-1 font-mono text-xs text-red-700">
              Correlation ID: {correlationId}
            </p>
          )}
        </div>
      )}

      {statusMessage && (
        <div
          role="status"
          aria-live="polite"
          className="rounded-lg border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800"
        >
          {statusMessage}
        </div>
      )}

      {usage && (
        <div className="rounded-lg border border-slate-200 bg-slate-50 px-4 py-3 text-xs text-slate-700">
          <span className="font-semibold">Usage:</span>{' '}
          Total {usage.totalRecords ?? 0} · Active {usage.activeRecords ?? 0} · Requests/hr{' '}
          {usage.requestsLastHour ?? 0} / {usage.quotaLimit ?? '∞'}
        </div>
      )}

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create page cleaner profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r66-profile-name" className="block text-xs font-semibold text-slate-700">
            Profile Name
          </label>
          <input
            id="r66-profile-name"
            type="text"
            required
            value={profileName}
            onChange={(e) => setProfileName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r66-cleanup-mode" className="block text-xs font-semibold text-slate-700">
            Cleanup Mode
          </label>
          <select
            id="r66-cleanup-mode"
            value={cleanupMode}
            onChange={(e) => setCleanupMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {CLEANUP_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r66-blank-threshold" className="block text-xs font-semibold text-slate-700">
            Blank Threshold (%)
          </label>
          <input
            id="r66-blank-threshold"
            type="number"
            min={50}
            max={100}
            step={0.5}
            value={blankThresholdPercent}
            onChange={(e) => setBlankThresholdPercent(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r66-deskew-degrees" className="block text-xs font-semibold text-slate-700">
            Deskew Max Degrees
          </label>
          <input
            id="r66-deskew-degrees"
            type="number"
            min={1}
            max={45}
            step={0.5}
            value={deskewMaxDegrees}
            onChange={(e) => setDeskewMaxDegrees(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r66-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r66-status"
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

        <div className="flex flex-col justify-center gap-2 pt-4">
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={removeDuplicatePages}
              onChange={(e) => setRemoveDuplicatePages(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Remove Duplicate Pages
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={preserveBookmarks}
              onChange={(e) => setPreserveBookmarks(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Preserve Bookmarks
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Cleaner Profile'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Profile</th>
              <th className="px-4 py-3">Mode</th>
              <th className="px-4 py-3">Threshold / Skew</th>
              <th className="px-4 py-3">Flags</th>
              <th className="px-4 py-3">Status</th>
              <th className="px-4 py-3">Ver</th>
              <th className="px-4 py-3 text-right">Actions</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-200 bg-white">
            {items.length === 0 ? (
              <tr>
                <td colSpan={7} className="px-4 py-8 text-center text-sm text-slate-500">
                  {uiState === 'loading'
                    ? 'Loading page cleaner profiles...'
                    : 'No page cleaner profiles found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.profileName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit cleanup mode for ${item.profileName}`}
                          value={editCleanupMode}
                          onChange={(e) => setEditCleanupMode(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {CLEANUP_MODE_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.cleanupMode
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit blank threshold for ${item.profileName}`}
                          type="number"
                          min={50}
                          max={100}
                          step={0.5}
                          value={editBlankThresholdPercent}
                          onChange={(e) => setEditBlankThresholdPercent(e.target.value)}
                          className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.blankThresholdPercent}% / ±${item.deskewMaxDegrees}°`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.removeDuplicatePages ? 'DupeFilter' : 'KeepDupes'} ·{' '}
                      {item.preserveBookmarks ? 'KeepBookmarks' : 'DropBookmarks'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.profileName}`}
                          value={editStatus}
                          onChange={(e) => setEditStatus(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {STATUS_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        <span className="rounded bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-800">
                          {item.status}
                        </span>
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-500">v{item.version}</td>
                    <td className="px-4 py-3 text-right">
                      <div className="inline-flex gap-2">
                        {isEditing ? (
                          <>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => void handleUpdate(item)}
                              className="rounded bg-indigo-600 px-2.5 py-1 text-xs font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
                            >
                              Save
                            </button>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => setEditingId(null)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                            >
                              Cancel
                            </button>
                          </>
                        ) : (
                          <>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => startEdit(item)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                            >
                              Edit
                            </button>
                            <button
                              type="button"
                              disabled={isBusy}
                              onClick={() => void handleDelete(item)}
                              className="rounded border border-red-200 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-50 disabled:opacity-50"
                            >
                              Delete
                            </button>
                          </>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>
    </section>
  );
}
