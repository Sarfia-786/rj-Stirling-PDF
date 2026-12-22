import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch7AuthConfig,
  Batch7UiState,
  R32_ENDPOINT,
  batch7Fetch,
  extractCollection,
  generateIdempotencyKey,
  getUiStateBadgeClasses,
  isBatch7ApiError,
} from './batch7Api';

export interface PluginRuntimeRecord {
  id: string;
  pluginSlug: string;
  pluginVersion: string;
  hookEvent: string;
  sandboxMemoryMb: number;
  sandboxTimeoutMs: number;
  enabled: boolean;
  status: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
}

interface R32PluginRuntimePanelProps {
  auth: Batch7AuthConfig;
}

const HOOK_EVENTS = [
  'ON_PDF_UPLOAD',
  'ON_OCR_COMPLETE',
  'ON_SIGN_BEFORE',
  'ON_EXPORT_AFTER',
  'ON_WEBHOOK_DISPATCH',
];

const STATUS_OPTIONS = ['ACTIVE', 'PAUSED', 'QUARANTINED', 'DEGRADED', 'DISABLED'];

export default function R32PluginRuntimePanel({ auth }: R32PluginRuntimePanelProps) {
  const [items, setItems] = useState<PluginRuntimeRecord[]>([]);
  const [uiState, setUiState] = useState<Batch7UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [pluginSlug, setPluginSlug] = useState<string>('watermark-compliance-hook');
  const [pluginVersion, setPluginVersion] = useState<string>('1.2.0');
  const [hookEvent, setHookEvent] = useState<string>('ON_PDF_UPLOAD');
  const [sandboxMemoryMb, setSandboxMemoryMb] = useState<string>('256');
  const [sandboxTimeoutMs, setSandboxTimeoutMs] = useState<string>('5000');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editEnabled, setEditEnabled] = useState<boolean>(true);
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadPlugins = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await batch7Fetch<unknown>(R32_ENDPOINT, auth, { method: 'GET' });
        const list = extractCollection<PluginRuntimeRecord>(res.data);
        setItems(list);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Plugin runtime reported degraded mode; showing cached registrations.');
        } else if (list.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch7ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(err instanceof Error ? err.message : 'Failed to load plugin hooks.');
          setUiState('error');
        }
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadPlugins();
  }, [loadPlugins]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const memoryMb = Number.parseInt(sandboxMemoryMb, 10);
    const timeoutMs = Number.parseInt(sandboxTimeoutMs, 10);
    if (!pluginSlug.trim() || !pluginVersion.trim() || !hookEvent.trim()) {
      setErrorMessage('Plugin slug, version, and hook event are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(memoryMb) || memoryMb <= 0 || !Number.isFinite(timeoutMs) || timeoutMs <= 0) {
      setErrorMessage('Sandbox memory (MB) and timeout (ms) must be positive numbers.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<PluginRuntimeRecord>(R32_ENDPOINT, auth, {
        method: 'POST',
        idempotencyKey: generateIdempotencyKey('r32-create'),
        body: {
          pluginSlug: pluginSlug.trim(),
          pluginVersion: pluginVersion.trim(),
          hookEvent: hookEvent.trim(),
          sandboxMemoryMb: memoryMb,
          sandboxTimeoutMs: timeoutMs,
        },
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Registered plugin "${pluginSlug.trim()}@${pluginVersion.trim()}".`);
      await loadPlugins(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to register plugin.');
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PluginRuntimeRecord) => {
    setEditingId(item.id);
    setEditEnabled(Boolean(item.enabled));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: PluginRuntimeRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<PluginRuntimeRecord>(
        `${R32_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'PATCH',
          idempotencyKey: generateIdempotencyKey('r32-patch'),
          body: {
            expectedVersion: item.version ?? 0,
            enabled: editEnabled,
            status: editStatus,
          },
        },
      );
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(
        `Updated plugin "${item.pluginSlug}" (${editEnabled ? 'enabled' : 'disabled'}, ${editStatus}).`,
      );
      await loadPlugins(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to update plugin.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: PluginRuntimeRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<void>(
        `${R32_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'DELETE',
          idempotencyKey: generateIdempotencyKey('r32-del'),
        },
      );
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Removed plugin "${item.pluginSlug}".`);
      await loadPlugins(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to delete plugin.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r32-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r32-heading" className="text-lg font-semibold text-slate-900">
            R43-F32 — Sandboxed Plugin &amp; Marketplace Hook Runtime
          </h2>
          <p className="text-xs text-slate-500 font-mono">{R32_ENDPOINT}</p>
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
            onClick={() => void loadPlugins()}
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
        aria-label="Register sandboxed plugin hook"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r32-plugin-slug" className="block text-xs font-semibold text-slate-700">
            Plugin Slug
          </label>
          <input
            id="r32-plugin-slug"
            type="text"
            required
            value={pluginSlug}
            onChange={(e) => setPluginSlug(e.target.value)}
            placeholder="watermark-compliance-hook"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r32-plugin-version" className="block text-xs font-semibold text-slate-700">
            Plugin Version
          </label>
          <input
            id="r32-plugin-version"
            type="text"
            required
            value={pluginVersion}
            onChange={(e) => setPluginVersion(e.target.value)}
            placeholder="1.2.0"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r32-hook-event" className="block text-xs font-semibold text-slate-700">
            Hook Event
          </label>
          <select
            id="r32-hook-event"
            value={hookEvent}
            onChange={(e) => setHookEvent(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {HOOK_EVENTS.map((ev) => (
              <option key={ev} value={ev}>
                {ev}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r32-memory-mb" className="block text-xs font-semibold text-slate-700">
            Sandbox Memory (MB)
          </label>
          <input
            id="r32-memory-mb"
            type="number"
            min={32}
            max={4096}
            required
            value={sandboxMemoryMb}
            onChange={(e) => setSandboxMemoryMb(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r32-timeout-ms" className="block text-xs font-semibold text-slate-700">
            Sandbox Timeout (ms)
          </label>
          <input
            id="r32-timeout-ms"
            type="number"
            min={100}
            max={60000}
            required
            value={sandboxTimeoutMs}
            onChange={(e) => setSandboxTimeoutMs(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="w-full rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50 md:w-auto"
          >
            {submitting ? 'Registering...' : 'Register Plugin'}
          </button>
        </div>
      </form>

      <div aria-label="Registered plugin hooks" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading sandboxed plugins...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No sandboxed plugins registered yet. Add a marketplace hook above.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Plugin</th>
                  <th scope="col" className="px-4 py-3">Hook Event</th>
                  <th scope="col" className="px-4 py-3">Sandbox Limits</th>
                  <th scope="col" className="px-4 py-3">Enabled / Status</th>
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
                        <div>
                          {item.pluginSlug}{' '}
                          <span className="font-mono text-xs text-slate-500">v{item.pluginVersion}</span>
                        </div>
                        <div className="font-mono text-xs text-slate-400">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">{item.hookEvent}</td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.sandboxMemoryMb} MB / {item.sandboxTimeoutMs} ms
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <div className="flex flex-wrap items-center gap-2">
                            <label
                              htmlFor={`r32-enabled-${item.id}`}
                              className="inline-flex items-center gap-1.5 text-xs text-slate-700"
                            >
                              <input
                                id={`r32-enabled-${item.id}`}
                                type="checkbox"
                                checked={editEnabled}
                                onChange={(e) => setEditEnabled(e.target.checked)}
                                className="h-3.5 w-3.5 rounded border-slate-300 text-indigo-600"
                              />
                              Enabled
                            </label>
                            <label htmlFor={`r32-status-${item.id}`} className="sr-only">
                              Plugin status
                            </label>
                            <select
                              id={`r32-status-${item.id}`}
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
                          </div>
                        ) : (
                          <div className="flex items-center gap-2">
                            <span
                              className={`rounded px-2 py-0.5 text-xs font-medium ${
                                item.enabled
                                  ? 'bg-emerald-100 text-emerald-800'
                                  : 'bg-slate-100 text-slate-600'
                              }`}
                            >
                              {item.enabled ? 'Enabled' : 'Disabled'}
                            </span>
                            <span className="font-semibold text-slate-800">{item.status}</span>
                            <span className="font-mono text-xs text-slate-500">v{item.version ?? 0}</span>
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
