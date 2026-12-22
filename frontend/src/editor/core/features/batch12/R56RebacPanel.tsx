import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch12AuthConfig,
  Batch12UiState,
  R56_ENDPOINT,
  RebacWorkspaceRecord,
  getUiStateBadgeClasses,
  isBatch12ApiError,
  rebacWorkspaceApi,
} from './batch12Api';

interface R56RebacPanelProps {
  auth: Batch12AuthConfig;
}

const RELATION_MODEL_OPTIONS = [
  'ZANZIBAR_TUPLE',
  'HIERARCHICAL_RBAC',
  'ABAC_HYBRID',
  'TEAM_ACL',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R56RebacPanel({ auth }: R56RebacPanelProps) {
  const [items, setItems] = useState<RebacWorkspaceRecord[]>([]);
  const [uiState, setUiState] = useState<Batch12UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [workspaceName, setWorkspaceName] = useState<string>('legal-review-vault');
  const [relationModel, setRelationModel] = useState<string>('ZANZIBAR_TUPLE');
  const [principalCount, setPrincipalCount] = useState<string>('25');
  const [auditRetentionDays, setAuditRetentionDays] = useState<string>('365');
  const [enforceImmutableLog, setEnforceImmutableLog] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editRelationModel, setEditRelationModel] = useState<string>('ZANZIBAR_TUPLE');
  const [editAuditRetentionDays, setEditAuditRetentionDays] = useState<string>('365');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await rebacWorkspaceApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'ReBAC workspace service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load ReBAC workspaces.',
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
    const parsedPrincipals = Number.parseInt(principalCount, 10);
    const parsedRetention = Number.parseInt(auditRetentionDays, 10);

    if (!workspaceName.trim()) {
      setErrorMessage('Workspace name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedPrincipals) || parsedPrincipals < 1 || parsedPrincipals > 100000) {
      setErrorMessage('Principal count must be an integer between 1 and 100000.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedRetention) || parsedRetention < 7 || parsedRetention > 3650) {
      setErrorMessage('Audit retention must be an integer between 7 and 3650 days.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await rebacWorkspaceApi.create(auth, {
        workspaceName: workspaceName.trim(),
        relationModel,
        principalCount: parsedPrincipals,
        auditRetentionDays: parsedRetention,
        enforceImmutableLog,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created ReBAC workspace "${workspaceName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create ReBAC workspace.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: RebacWorkspaceRecord) => {
    setEditingId(item.id);
    setEditRelationModel(item.relationModel || 'ZANZIBAR_TUPLE');
    setEditAuditRetentionDays(String(item.auditRetentionDays ?? 365));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: RebacWorkspaceRecord) => {
    const parsedRetention = Number.parseInt(editAuditRetentionDays, 10);
    if (!Number.isFinite(parsedRetention) || parsedRetention < 7 || parsedRetention > 3650) {
      setErrorMessage('Audit retention must be an integer between 7 and 3650 days.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await rebacWorkspaceApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        relationModel: editRelationModel,
        auditRetentionDays: parsedRetention,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated ReBAC workspace "${item.workspaceName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update ReBAC workspace.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: RebacWorkspaceRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await rebacWorkspaceApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted ReBAC workspace "${item.workspaceName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete ReBAC workspace.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r56-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r56-heading" className="text-lg font-semibold text-slate-900">
            R43-F56 — R22 ReBAC Workspace &amp; Audit Trail
          </h2>
          <p className="font-mono text-xs text-slate-500">{R56_ENDPOINT}</p>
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
        aria-label="Create ReBAC workspace"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r56-workspace-name" className="block text-xs font-semibold text-slate-700">
            Workspace Name
          </label>
          <input
            id="r56-workspace-name"
            type="text"
            required
            value={workspaceName}
            onChange={(e) => setWorkspaceName(e.target.value)}
            placeholder="legal-review-vault"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r56-relation-model" className="block text-xs font-semibold text-slate-700">
            Relation Model
          </label>
          <select
            id="r56-relation-model"
            value={relationModel}
            onChange={(e) => setRelationModel(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {RELATION_MODEL_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r56-principal-count" className="block text-xs font-semibold text-slate-700">
            Principal Count (1–100000)
          </label>
          <input
            id="r56-principal-count"
            type="number"
            min={1}
            max={100000}
            required
            value={principalCount}
            onChange={(e) => setPrincipalCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r56-audit-retention" className="block text-xs font-semibold text-slate-700">
            Audit Retention Days (7–3650)
          </label>
          <input
            id="r56-audit-retention"
            type="number"
            min={7}
            max={3650}
            required
            value={auditRetentionDays}
            onChange={(e) => setAuditRetentionDays(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r56-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r56-status"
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
          <label htmlFor="r56-immutable-log" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r56-immutable-log"
              type="checkbox"
              checked={enforceImmutableLog}
              onChange={(e) => setEnforceImmutableLog(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Enforce Immutable Audit Log
          </label>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Workspace'}
          </button>
        </div>
      </form>

      <div aria-label="ReBAC workspaces list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading ReBAC workspaces...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No ReBAC workspaces configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Workspace Name</th>
                  <th scope="col" className="px-4 py-3">Relation Model</th>
                  <th scope="col" className="px-4 py-3">Retention</th>
                  <th scope="col" className="px-4 py-3">Principals &amp; Log</th>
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
                            <label htmlFor={`r56-edit-model-${item.id}`} className="sr-only">
                              Relation model
                            </label>
                            <select
                              id={`r56-edit-model-${item.id}`}
                              value={editRelationModel}
                              onChange={(e) => setEditRelationModel(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {RELATION_MODEL_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.relationModel}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r56-edit-retention-${item.id}`} className="sr-only">
                              Audit retention days
                            </label>
                            <input
                              id={`r56-edit-retention-${item.id}`}
                              type="number"
                              min={7}
                              max={3650}
                              value={editAuditRetentionDays}
                              onChange={(e) => setEditAuditRetentionDays(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.auditRetentionDays}d</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.principalCount}
                        {item.enforceImmutableLog ? ' · immutable' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r56-edit-status-${item.id}`} className="sr-only">
                              Workspace status
                            </label>
                            <select
                              id={`r56-edit-status-${item.id}`}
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
