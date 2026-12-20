import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch16AuthConfig,
  Batch16UiState,
  Batch16UsageMetrics,
  R76_ENDPOINT,
  TauriStudioRecord,
  getUiStateBadgeClasses,
  isBatch16ApiError,
  tauriStudioApi,
} from './batch16Api';

interface R76TauriStudioPanelProps {
  auth: Batch16AuthConfig;
}

const TARGET_PLATFORM_OPTIONS = [
  'MACOS_APPLE_SILICON',
  'MACOS_INTEL',
  'WINDOWS_X64',
  'WINDOWS_ARM64',
  'LINUX_APPIMAGE',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R76TauriStudioPanel({ auth }: R76TauriStudioPanelProps) {
  const [items, setItems] = useState<TauriStudioRecord[]>([]);
  const [usage, setUsage] = useState<Batch16UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch16UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [profileName, setProfileName] = useState<string>('desktop-batch-studio');
  const [targetPlatform, setTargetPlatform] = useState<string>('MACOS_APPLE_SILICON');
  const [globalHotkey, setGlobalHotkey] = useState<string>('CmdOrCtrl+Shift+P');
  const [batchConcurrency, setBatchConcurrency] = useState<string>('4');
  const [offlineWatchFolder, setOfflineWatchFolder] = useState<boolean>(true);
  const [hardwareAccelEnabled, setHardwareAccelEnabled] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editGlobalHotkey, setEditGlobalHotkey] = useState<string>('CmdOrCtrl+Shift+P');
  const [editBatchConcurrency, setEditBatchConcurrency] = useState<string>('4');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await tauriStudioApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Tauri desktop studio responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch16ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load Tauri studio profiles.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await tauriStudioApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch16ApiError(err)) {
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
    const parsedConcurrency = Number.parseInt(batchConcurrency, 10);

    if (!profileName.trim()) {
      setErrorMessage('Profile name is required.');
      setUiState('error');
      return;
    }
    if (!globalHotkey.trim()) {
      setErrorMessage('Global hotkey binding is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedConcurrency) || parsedConcurrency < 1 || parsedConcurrency > 64) {
      setErrorMessage('Batch concurrency must be between 1 and 64.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await tauriStudioApi.create(auth, {
        profileName: profileName.trim(),
        targetPlatform,
        globalHotkey: globalHotkey.trim(),
        batchConcurrency: parsedConcurrency,
        offlineWatchFolder,
        hardwareAccelEnabled,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created Tauri studio profile "${profileName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create Tauri studio profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: TauriStudioRecord) => {
    setEditingId(item.id);
    setEditGlobalHotkey(item.globalHotkey || 'CmdOrCtrl+Shift+P');
    setEditBatchConcurrency(String(item.batchConcurrency ?? 4));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: TauriStudioRecord) => {
    const parsedConcurrency = Number.parseInt(editBatchConcurrency, 10);
    if (!Number.isFinite(parsedConcurrency) || parsedConcurrency < 1 || parsedConcurrency > 64) {
      setErrorMessage('Batch concurrency must be between 1 and 64.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await tauriStudioApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        globalHotkey: editGlobalHotkey.trim(),
        batchConcurrency: parsedConcurrency,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated Tauri studio profile "${item.profileName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update Tauri studio profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: TauriStudioRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await tauriStudioApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted Tauri studio profile "${item.profileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete Tauri studio profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r76-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r76-heading" className="text-lg font-semibold text-slate-900">
            R43-F76 — Tauri Desktop Studio (Batch + Hotkey)
          </h2>
          <p className="font-mono text-xs text-slate-500">{R76_ENDPOINT}</p>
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
        aria-label="Create Tauri desktop studio profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r76-profile-name" className="block text-xs font-semibold text-slate-700">
            Profile Name
          </label>
          <input
            id="r76-profile-name"
            type="text"
            required
            value={profileName}
            onChange={(e) => setProfileName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r76-target-platform" className="block text-xs font-semibold text-slate-700">
            Target Platform
          </label>
          <select
            id="r76-target-platform"
            value={targetPlatform}
            onChange={(e) => setTargetPlatform(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {TARGET_PLATFORM_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r76-global-hotkey" className="block text-xs font-semibold text-slate-700">
            Global Hotkey
          </label>
          <input
            id="r76-global-hotkey"
            type="text"
            required
            value={globalHotkey}
            onChange={(e) => setGlobalHotkey(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r76-batch-concurrency" className="block text-xs font-semibold text-slate-700">
            Batch Concurrency
          </label>
          <input
            id="r76-batch-concurrency"
            type="number"
            min={1}
            max={64}
            step={1}
            value={batchConcurrency}
            onChange={(e) => setBatchConcurrency(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r76-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r76-status"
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
              checked={offlineWatchFolder}
              onChange={(e) => setOfflineWatchFolder(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Offline Watch Folder
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={hardwareAccelEnabled}
              onChange={(e) => setHardwareAccelEnabled(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Hardware Acceleration
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Studio Profile'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Profile</th>
              <th className="px-4 py-3">Platform</th>
              <th className="px-4 py-3">Hotkey</th>
              <th className="px-4 py-3">Concurrency</th>
              <th className="px-4 py-3">Flags</th>
              <th className="px-4 py-3">Status</th>
              <th className="px-4 py-3">Ver</th>
              <th className="px-4 py-3 text-right">Actions</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-200 bg-white">
            {items.length === 0 ? (
              <tr>
                <td colSpan={8} className="px-4 py-8 text-center text-sm text-slate-500">
                  {uiState === 'loading'
                    ? 'Loading Tauri studio profiles...'
                    : 'No Tauri studio profiles found for this tenant.'}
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
                      {item.targetPlatform}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit global hotkey for ${item.profileName}`}
                          type="text"
                          value={editGlobalHotkey}
                          onChange={(e) => setEditGlobalHotkey(e.target.value)}
                          className="w-36 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        item.globalHotkey
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit batch concurrency for ${item.profileName}`}
                          type="number"
                          min={1}
                          max={64}
                          value={editBatchConcurrency}
                          onChange={(e) => setEditBatchConcurrency(e.target.value)}
                          className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.batchConcurrency}x`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.offlineWatchFolder ? 'WatchFolder' : 'Manual'} ·{' '}
                      {item.hardwareAccelEnabled ? 'GPU' : 'CPU'}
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
