import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch12AuthConfig,
  Batch12UiState,
  McpServerRecord,
  R60_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch12ApiError,
  mcpServerApi,
} from './batch12Api';

interface R60McpServerPanelProps {
  auth: Batch12AuthConfig;
}

const TRANSPORT_MODE_OPTIONS = [
  'STREAMABLE_HTTP',
  'SSE_LEGACY',
  'STDIO_BRIDGE',
  'GRPC_GATEWAY',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R60McpServerPanel({ auth }: R60McpServerPanelProps) {
  const [items, setItems] = useState<McpServerRecord[]>([]);
  const [uiState, setUiState] = useState<Batch12UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [serverName, setServerName] = useState<string>('stirling-pdf-mcp-prod');
  const [transportMode, setTransportMode] = useState<string>('STREAMABLE_HTTP');
  const [maxConcurrentTools, setMaxConcurrentTools] = useState<string>('8');
  const [sandboxStrictMode, setSandboxStrictMode] = useState<boolean>(true);
  const [auditToolCalls, setAuditToolCalls] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editTransportMode, setEditTransportMode] = useState<string>('STREAMABLE_HTTP');
  const [editMaxTools, setEditMaxTools] = useState<string>('8');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await mcpServerApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'MCP server registry responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load MCP server configurations.',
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
    const parsedTools = Number.parseInt(maxConcurrentTools, 10);

    if (!serverName.trim()) {
      setErrorMessage('Server name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedTools) || parsedTools < 1 || parsedTools > 128) {
      setErrorMessage('Max concurrent tools must be an integer between 1 and 128.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await mcpServerApi.create(auth, {
        serverName: serverName.trim(),
        transportMode,
        maxConcurrentTools: parsedTools,
        sandboxStrictMode,
        auditToolCalls,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created MCP server "${serverName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create MCP server configuration.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: McpServerRecord) => {
    setEditingId(item.id);
    setEditTransportMode(item.transportMode || 'STREAMABLE_HTTP');
    setEditMaxTools(String(item.maxConcurrentTools ?? 8));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: McpServerRecord) => {
    const parsedTools = Number.parseInt(editMaxTools, 10);
    if (!Number.isFinite(parsedTools) || parsedTools < 1 || parsedTools > 128) {
      setErrorMessage('Max concurrent tools must be an integer between 1 and 128.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await mcpServerApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        transportMode: editTransportMode,
        maxConcurrentTools: parsedTools,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated MCP server "${item.serverName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update MCP server configuration.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: McpServerRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await mcpServerApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted MCP server "${item.serverName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete MCP server configuration.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r60-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r60-heading" className="text-lg font-semibold text-slate-900">
            R43-F60 — MCP Server for Agentic PDF Ops
          </h2>
          <p className="font-mono text-xs text-slate-500">{R60_ENDPOINT}</p>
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
        aria-label="Create MCP server configuration"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r60-server-name" className="block text-xs font-semibold text-slate-700">
            Server Name
          </label>
          <input
            id="r60-server-name"
            type="text"
            required
            value={serverName}
            onChange={(e) => setServerName(e.target.value)}
            placeholder="stirling-pdf-mcp-prod"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r60-transport-mode" className="block text-xs font-semibold text-slate-700">
            Transport Mode
          </label>
          <select
            id="r60-transport-mode"
            value={transportMode}
            onChange={(e) => setTransportMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {TRANSPORT_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r60-max-tools" className="block text-xs font-semibold text-slate-700">
            Max Concurrent Tools (1–128)
          </label>
          <input
            id="r60-max-tools"
            type="number"
            min={1}
            max={128}
            required
            value={maxConcurrentTools}
            onChange={(e) => setMaxConcurrentTools(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r60-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r60-status"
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
          <label htmlFor="r60-sandbox-strict" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r60-sandbox-strict"
              type="checkbox"
              checked={sandboxStrictMode}
              onChange={(e) => setSandboxStrictMode(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Sandbox Strict Mode
          </label>

          <label htmlFor="r60-audit-tools" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r60-audit-tools"
              type="checkbox"
              checked={auditToolCalls}
              onChange={(e) => setAuditToolCalls(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Audit Tool Calls
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create MCP Server'}
          </button>
        </div>
      </form>

      <div aria-label="MCP server configurations list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading MCP server configurations...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No MCP server configurations yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Server Name</th>
                  <th scope="col" className="px-4 py-3">Transport</th>
                  <th scope="col" className="px-4 py-3">Max Tools</th>
                  <th scope="col" className="px-4 py-3">Security</th>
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
                        <div>{item.serverName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r60-edit-transport-${item.id}`} className="sr-only">
                              Transport mode
                            </label>
                            <select
                              id={`r60-edit-transport-${item.id}`}
                              value={editTransportMode}
                              onChange={(e) => setEditTransportMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {TRANSPORT_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.transportMode}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r60-edit-tools-${item.id}`} className="sr-only">
                              Max concurrent tools
                            </label>
                            <input
                              id={`r60-edit-tools-${item.id}`}
                              type="number"
                              min={1}
                              max={128}
                              value={editMaxTools}
                              onChange={(e) => setEditMaxTools(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.maxConcurrentTools}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.sandboxStrictMode ? 'sandboxed' : 'relaxed'}
                        {item.auditToolCalls ? ' · audited' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r60-edit-status-${item.id}`} className="sr-only">
                              Server status
                            </label>
                            <select
                              id={`r60-edit-status-${item.id}`}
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
