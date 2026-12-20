import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch15AuthConfig,
  Batch15UiState,
  Batch15UsageMetrics,
  ExtDockRecord,
  R74_ENDPOINT,
  extDockApi,
  getUiStateBadgeClasses,
  isBatch15ApiError,
} from './batch15Api';

interface R74ExtDockPanelProps {
  auth: Batch15AuthConfig;
}

const BROWSER_TARGET_OPTIONS = [
  'CHROME_AND_EDGE',
  'CHROME_ENTERPRISE',
  'EDGE_WORKPLACE',
  'CHROMIUM_MANAGED',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R74ExtDockPanel({ auth }: R74ExtDockPanelProps) {
  const [items, setItems] = useState<ExtDockRecord[]>([]);
  const [usage, setUsage] = useState<Batch15UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch15UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [dockProfileName, setDockProfileName] = useState<string>('quick-pdf-enterprise-dock');
  const [browserTarget, setBrowserTarget] = useState<string>('CHROME_AND_EDGE');
  const [hotkeyBinding, setHotkeyBinding] = useState<string>('Ctrl+Shift+P');
  const [maxQuickActions, setMaxQuickActions] = useState<string>('6');
  const [captureSelectionOnly, setCaptureSelectionOnly] = useState<boolean>(false);
  const [syncEnterprisePolicy, setSyncEnterprisePolicy] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editBrowserTarget, setEditBrowserTarget] = useState<string>('CHROME_AND_EDGE');
  const [editMaxQuickActions, setEditMaxQuickActions] = useState<string>('6');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await extDockApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Extension quick-dock service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch15ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load extension quick-dock profiles.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await extDockApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch15ApiError(err)) {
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
    const parsedMaxActions = Number.parseInt(maxQuickActions, 10);

    if (!dockProfileName.trim()) {
      setErrorMessage('Dock profile name is required.');
      setUiState('error');
      return;
    }
    if (!hotkeyBinding.trim()) {
      setErrorMessage('Hotkey binding is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedMaxActions) || parsedMaxActions < 1 || parsedMaxActions > 20) {
      setErrorMessage('Max quick actions must be between 1 and 20.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await extDockApi.create(auth, {
        dockProfileName: dockProfileName.trim(),
        browserTarget,
        hotkeyBinding: hotkeyBinding.trim(),
        maxQuickActions: parsedMaxActions,
        captureSelectionOnly,
        syncEnterprisePolicy,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created extension quick-dock profile "${dockProfileName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create extension quick-dock profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: ExtDockRecord) => {
    setEditingId(item.id);
    setEditBrowserTarget(item.browserTarget || 'CHROME_AND_EDGE');
    setEditMaxQuickActions(String(item.maxQuickActions ?? 6));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: ExtDockRecord) => {
    const parsedMaxActions = Number.parseInt(editMaxQuickActions, 10);
    if (!Number.isFinite(parsedMaxActions) || parsedMaxActions < 1 || parsedMaxActions > 20) {
      setErrorMessage('Max quick actions must be between 1 and 20.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await extDockApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        browserTarget: editBrowserTarget,
        maxQuickActions: parsedMaxActions,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated quick-dock "${item.dockProfileName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update extension quick-dock profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: ExtDockRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await extDockApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted quick-dock "${item.dockProfileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete extension quick-dock profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r74-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r74-heading" className="text-lg font-semibold text-slate-900">
            R43-F74 — Chrome/Edge Extension Quick-PDF Dock
          </h2>
          <p className="font-mono text-xs text-slate-500">{R74_ENDPOINT}</p>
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
        aria-label="Create extension quick-dock profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r74-dock-name" className="block text-xs font-semibold text-slate-700">
            Dock Profile Name
          </label>
          <input
            id="r74-dock-name"
            type="text"
            required
            value={dockProfileName}
            onChange={(e) => setDockProfileName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r74-browser-target" className="block text-xs font-semibold text-slate-700">
            Browser Target
          </label>
          <select
            id="r74-browser-target"
            value={browserTarget}
            onChange={(e) => setBrowserTarget(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {BROWSER_TARGET_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r74-hotkey" className="block text-xs font-semibold text-slate-700">
            Hotkey Binding
          </label>
          <input
            id="r74-hotkey"
            type="text"
            required
            value={hotkeyBinding}
            onChange={(e) => setHotkeyBinding(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r74-max-actions" className="block text-xs font-semibold text-slate-700">
            Max Quick Actions
          </label>
          <input
            id="r74-max-actions"
            type="number"
            min={1}
            max={20}
            value={maxQuickActions}
            onChange={(e) => setMaxQuickActions(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r74-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r74-status"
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
              checked={captureSelectionOnly}
              onChange={(e) => setCaptureSelectionOnly(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Capture Selection Only
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={syncEnterprisePolicy}
              onChange={(e) => setSyncEnterprisePolicy(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Sync Enterprise Policy
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Quick-Dock Profile'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Profile</th>
              <th className="px-4 py-3">Browser</th>
              <th className="px-4 py-3">Hotkey</th>
              <th className="px-4 py-3">Actions Cap</th>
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
                    ? 'Loading extension quick-dock profiles...'
                    : 'No extension quick-dock profiles found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.dockProfileName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit browser target for ${item.dockProfileName}`}
                          value={editBrowserTarget}
                          onChange={(e) => setEditBrowserTarget(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {BROWSER_TARGET_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.browserTarget
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.hotkeyBinding}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max quick actions for ${item.dockProfileName}`}
                          type="number"
                          min={1}
                          max={20}
                          value={editMaxQuickActions}
                          onChange={(e) => setEditMaxQuickActions(e.target.value)}
                          className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.maxQuickActions}`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.captureSelectionOnly ? 'Selection' : 'FullPage'} ·{' '}
                      {item.syncEnterprisePolicy ? 'PolicySync' : 'LocalOnly'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.dockProfileName}`}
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
