import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch8AuthConfig,
  Batch8UiState,
  PlatformIntegrationRecord,
  R40_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch8ApiError,
  platformIntegrationApi,
} from './batch8Api';

interface R40PlatformIntegrationPanelProps {
  auth: Batch8AuthConfig;
}

const ROLLOUT_STAGE_OPTIONS = ['CANARY', 'BLUE_GREEN', 'STAGED_25', 'STAGED_50', 'GA'];
const STATUS_OPTIONS = ['DRAFT', 'VALIDATING', 'ACTIVE', 'DEGRADED', 'ROLLED_BACK', 'ARCHIVED'];

function parseModuleEdges(raw: string): string[] {
  return raw
    .split(',')
    .map((edge) => edge.trim())
    .filter(Boolean);
}

export default function R40PlatformIntegrationPanel({ auth }: R40PlatformIntegrationPanelProps) {
  const [items, setItems] = useState<PlatformIntegrationRecord[]>([]);
  const [uiState, setUiState] = useState<Batch8UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [manifestName, setManifestName] = useState<string>('stirling-platform-v43-ga');
  const [rolloutStage, setRolloutStage] = useState<string>('CANARY');
  const [healthQuorumPct, setHealthQuorumPct] = useState<string>('95');
  const [moduleEdgesText, setModuleEdgesText] = useState<string>(
    'r36->r40, r37->r40, r38->r40, r39->r40',
  );
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editRolloutStage, setEditRolloutStage] = useState<string>('CANARY');
  const [editHealthQuorumPct, setEditHealthQuorumPct] = useState<string>('95');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await platformIntegrationApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Platform integration service responded in degraded mode; showing latest manifests.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch8ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error
              ? err.message
              : 'Failed to load platform integration manifests.',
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
    const parsedQuorum = Number.parseInt(healthQuorumPct, 10);
    const moduleEdges = parseModuleEdges(moduleEdgesText);

    if (!manifestName.trim() || moduleEdges.length === 0) {
      setErrorMessage('Manifest name and at least one module edge are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedQuorum) || parsedQuorum < 1 || parsedQuorum > 100) {
      setErrorMessage('Health quorum percentage must be an integer between 1 and 100.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await platformIntegrationApi.create(auth, {
        manifestName: manifestName.trim(),
        rolloutStage,
        healthQuorumPct: parsedQuorum,
        moduleEdges,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created platform integration manifest "${manifestName.trim()}".`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error
            ? err.message
            : 'Failed to create platform integration manifest.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PlatformIntegrationRecord) => {
    setEditingId(item.id);
    setEditRolloutStage(item.rolloutStage || 'CANARY');
    setEditHealthQuorumPct(String(item.healthQuorumPct ?? 95));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: PlatformIntegrationRecord) => {
    const parsedQuorum = Number.parseInt(editHealthQuorumPct, 10);
    if (!Number.isFinite(parsedQuorum) || parsedQuorum < 1 || parsedQuorum > 100) {
      setErrorMessage('Health quorum percentage must be an integer between 1 and 100.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await platformIntegrationApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        rolloutStage: editRolloutStage,
        healthQuorumPct: parsedQuorum,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated manifest "${item.manifestName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error
            ? err.message
            : 'Failed to update platform integration manifest.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: PlatformIntegrationRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await platformIntegrationApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted platform integration manifest "${item.manifestName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error
            ? err.message
            : 'Failed to delete platform integration manifest.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r40-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r40-heading" className="text-lg font-semibold text-slate-900">
            R43-F40 — Final Platform Integration
          </h2>
          <p className="font-mono text-xs text-slate-500">{R40_ENDPOINT}</p>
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
        aria-label="Create platform integration manifest"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r40-manifest-name" className="block text-xs font-semibold text-slate-700">
            Manifest Name
          </label>
          <input
            id="r40-manifest-name"
            type="text"
            required
            value={manifestName}
            onChange={(e) => setManifestName(e.target.value)}
            placeholder="stirling-platform-v43-ga"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r40-rollout-stage" className="block text-xs font-semibold text-slate-700">
            Rollout Stage
          </label>
          <select
            id="r40-rollout-stage"
            value={rolloutStage}
            onChange={(e) => setRolloutStage(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {ROLLOUT_STAGE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label
            htmlFor="r40-health-quorum-pct"
            className="block text-xs font-semibold text-slate-700"
          >
            Health Quorum (%)
          </label>
          <input
            id="r40-health-quorum-pct"
            type="number"
            min={1}
            max={100}
            required
            value={healthQuorumPct}
            onChange={(e) => setHealthQuorumPct(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r40-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r40-status"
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

        <div className="md:col-span-2">
          <label htmlFor="r40-module-edges" className="block text-xs font-semibold text-slate-700">
            Module Edges (comma-separated)
          </label>
          <input
            id="r40-module-edges"
            type="text"
            required
            value={moduleEdgesText}
            onChange={(e) => setModuleEdgesText(e.target.value)}
            placeholder="r36->r40, r37->r40, r38->r40, r39->r40"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-xs text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-end justify-end md:col-span-2">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Manifest'}
          </button>
        </div>
      </form>

      <div aria-label="Platform integration manifests list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading platform integration manifests...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No platform integration manifests configured yet. Use the form above to register one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Manifest</th>
                  <th scope="col" className="px-4 py-3">Rollout Stage</th>
                  <th scope="col" className="px-4 py-3">Health Quorum</th>
                  <th scope="col" className="px-4 py-3">Module Edges</th>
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
                        <div>{item.manifestName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r40-edit-stage-${item.id}`} className="sr-only">
                              Rollout stage
                            </label>
                            <select
                              id={`r40-edit-stage-${item.id}`}
                              value={editRolloutStage}
                              onChange={(e) => setEditRolloutStage(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {ROLLOUT_STAGE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="inline-block rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                            {item.rolloutStage}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r40-edit-quorum-${item.id}`} className="sr-only">
                              Health quorum percentage
                            </label>
                            <input
                              id={`r40-edit-quorum-${item.id}`}
                              type="number"
                              min={1}
                              max={100}
                              value={editHealthQuorumPct}
                              onChange={(e) => setEditHealthQuorumPct(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.healthQuorumPct}%
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {Array.isArray(item.moduleEdges) && item.moduleEdges.length > 0
                          ? item.moduleEdges.join(', ')
                          : '—'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r40-edit-status-${item.id}`} className="sr-only">
                              Manifest status
                            </label>
                            <select
                              id={`r40-edit-status-${item.id}`}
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
