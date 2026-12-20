import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch9AuthConfig,
  Batch9UiState,
  R43_ENDPOINT,
  WasmOpfsRecord,
  getUiStateBadgeClasses,
  isBatch9ApiError,
  wasmOpfsApi,
} from './batch9Api';

interface R43WasmOpfsPanelProps {
  auth: Batch9AuthConfig;
}

const STATUS_OPTIONS = ['PENDING', 'INITIALIZING', 'ACTIVE', 'OFFLINE_READY', 'DEGRADED', 'ARCHIVED'];

export default function R43WasmOpfsPanel({ auth }: R43WasmOpfsPanelProps) {
  const [items, setItems] = useState<WasmOpfsRecord[]>([]);
  const [uiState, setUiState] = useState<Batch9UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [workspaceName, setWorkspaceName] = useState<string>('local-vault-primary');
  const [opfsQuotaMb, setOpfsQuotaMb] = useState<string>('512');
  const [wasmModuleVersion, setWasmModuleVersion] = useState<string>('2.4.0');
  const [offlineEnabled, setOfflineEnabled] = useState<boolean>(true);
  const [zeroUploadEnforced, setZeroUploadEnforced] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editQuotaMb, setEditQuotaMb] = useState<string>('512');
  const [editModuleVersion, setEditModuleVersion] = useState<string>('2.4.0');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await wasmOpfsApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'WASM+OPFS registry responded in degraded mode; showing latest workspaces.',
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
            err instanceof Error ? err.message : 'Failed to load WASM+OPFS workspace configs.',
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
    const parsedQuota = Number.parseInt(opfsQuotaMb, 10);

    if (!workspaceName.trim() || !wasmModuleVersion.trim()) {
      setErrorMessage('Workspace name and WASM module version are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedQuota) || parsedQuota < 16) {
      setErrorMessage('OPFS quota must be an integer of at least 16 MB.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await wasmOpfsApi.create(auth, {
        workspaceName: workspaceName.trim(),
        opfsQuotaMb: parsedQuota,
        wasmModuleVersion: wasmModuleVersion.trim(),
        offlineEnabled,
        zeroUploadEnforced,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created WASM+OPFS zero-upload workspace "${workspaceName.trim()}".`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create WASM+OPFS workspace.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: WasmOpfsRecord) => {
    setEditingId(item.id);
    setEditQuotaMb(String(item.opfsQuotaMb ?? 512));
    setEditModuleVersion(item.wasmModuleVersion || '2.4.0');
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: WasmOpfsRecord) => {
    const parsedQuota = Number.parseInt(editQuotaMb, 10);
    if (!Number.isFinite(parsedQuota) || parsedQuota < 16) {
      setErrorMessage('OPFS quota must be an integer of at least 16 MB.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await wasmOpfsApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        opfsQuotaMb: parsedQuota,
        wasmModuleVersion: editModuleVersion.trim(),
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated workspace "${item.workspaceName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update WASM+OPFS workspace.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: WasmOpfsRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await wasmOpfsApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted WASM+OPFS workspace "${item.workspaceName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete WASM+OPFS workspace.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r43-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r43-heading" className="text-lg font-semibold text-slate-900">
            R43-F43 — Browser WASM+OPFS Zero-Upload Mode
          </h2>
          <p className="font-mono text-xs text-slate-500">{R43_ENDPOINT}</p>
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
        aria-label="Create WASM OPFS zero-upload workspace"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r43-workspace-name" className="block text-xs font-semibold text-slate-700">
            Workspace Name
          </label>
          <input
            id="r43-workspace-name"
            type="text"
            required
            value={workspaceName}
            onChange={(e) => setWorkspaceName(e.target.value)}
            placeholder="local-vault-primary"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r43-wasm-version" className="block text-xs font-semibold text-slate-700">
            WASM Module Version
          </label>
          <input
            id="r43-wasm-version"
            type="text"
            required
            value={wasmModuleVersion}
            onChange={(e) => setWasmModuleVersion(e.target.value)}
            placeholder="2.4.0"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r43-opfs-quota" className="block text-xs font-semibold text-slate-700">
            OPFS Quota (MB)
          </label>
          <input
            id="r43-opfs-quota"
            type="number"
            min={16}
            required
            value={opfsQuotaMb}
            onChange={(e) => setOpfsQuotaMb(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r43-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r43-status"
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
          <label htmlFor="r43-offline-enabled" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r43-offline-enabled"
              type="checkbox"
              checked={offlineEnabled}
              onChange={(e) => setOfflineEnabled(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Offline Processing Enabled
          </label>
          <label htmlFor="r43-zero-upload" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r43-zero-upload"
              type="checkbox"
              checked={zeroUploadEnforced}
              onChange={(e) => setZeroUploadEnforced(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Enforce Zero-Upload
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Workspace'}
          </button>
        </div>
      </form>

      <div aria-label="WASM OPFS workspaces list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading WASM+OPFS workspaces...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No WASM+OPFS workspaces configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Workspace</th>
                  <th scope="col" className="px-4 py-3">WASM Ver</th>
                  <th scope="col" className="px-4 py-3">OPFS Quota</th>
                  <th scope="col" className="px-4 py-3">Policy</th>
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
                        <div>{item.workspaceName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r43-edit-ver-${item.id}`} className="sr-only">
                              WASM module version
                            </label>
                            <input
                              id={`r43-edit-ver-${item.id}`}
                              type="text"
                              value={editModuleVersion}
                              onChange={(e) => setEditModuleVersion(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.wasmModuleVersion}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r43-edit-quota-${item.id}`} className="sr-only">
                              OPFS quota MB
                            </label>
                            <input
                              id={`r43-edit-quota-${item.id}`}
                              type="number"
                              min={16}
                              value={editQuotaMb}
                              onChange={(e) => setEditQuotaMb(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.opfsQuotaMb} MB
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.offlineEnabled ? 'Offline' : 'Online'}
                        {' · '}
                        {item.zeroUploadEnforced ? 'Zero-upload' : 'Sync allowed'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r43-edit-status-${item.id}`} className="sr-only">
                              Workspace status
                            </label>
                            <select
                              id={`r43-edit-status-${item.id}`}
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
