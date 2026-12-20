import React, { useCallback, useEffect, useState } from 'react';
import {
  AutoExecRecord,
  Batch16AuthConfig,
  Batch16UiState,
  Batch16UsageMetrics,
  R80_ENDPOINT,
  autoExecApi,
  getUiStateBadgeClasses,
  isBatch16ApiError,
} from './batch16Api';

interface R80AutoExecPanelProps {
  auth: Batch16AuthConfig;
}

const EXECUTION_MODE_OPTIONS = [
  'DRY_RUN_PREVIEW',
  'SUPERVISED_STEP_BY_STEP',
  'AUTONOMOUS_SANDBOX',
  'SCHEDULED_BATCH_NL',
];
const SAFETY_POLICY_OPTIONS = [
  'STRICT_READ_ONLY',
  'REVERSIBLE_OPS_ONLY',
  'ENTERPRISE_STANDARD',
  'FULL_PIPELINE_APPROVED',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R80AutoExecPanel({ auth }: R80AutoExecPanelProps) {
  const [items, setItems] = useState<AutoExecRecord[]>([]);
  const [usage, setUsage] = useState<Batch16UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch16UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [workflowName, setWorkflowName] = useState<string>('invoice-ocr-redact-nl');
  const [executionMode, setExecutionMode] = useState<string>('SUPERVISED_STEP_BY_STEP');
  const [safetyPolicyTier, setSafetyPolicyTier] = useState<string>('REVERSIBLE_OPS_ONLY');
  const [maxChainSteps, setMaxChainSteps] = useState<string>('8');
  const [requireHumanCheckpoint, setRequireHumanCheckpoint] = useState<boolean>(true);
  const [emitSignedAuditLog, setEmitSignedAuditLog] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editExecutionMode, setEditExecutionMode] = useState<string>('SUPERVISED_STEP_BY_STEP');
  const [editMaxChainSteps, setEditMaxChainSteps] = useState<string>('8');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await autoExecApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Autonomous NL execution responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load autonomous NL workflows.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await autoExecApi.getUsage(auth);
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
    const parsedSteps = Number.parseInt(maxChainSteps, 10);

    if (!workflowName.trim()) {
      setErrorMessage('Workflow name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedSteps) || parsedSteps < 1 || parsedSteps > 50) {
      setErrorMessage('Max chain steps must be between 1 and 50.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await autoExecApi.create(auth, {
        workflowName: workflowName.trim(),
        executionMode,
        safetyPolicyTier,
        maxChainSteps: parsedSteps,
        requireHumanCheckpoint,
        emitSignedAuditLog,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created autonomous NL workflow "${workflowName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create autonomous NL workflow.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AutoExecRecord) => {
    setEditingId(item.id);
    setEditExecutionMode(item.executionMode || 'SUPERVISED_STEP_BY_STEP');
    setEditMaxChainSteps(String(item.maxChainSteps ?? 8));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: AutoExecRecord) => {
    const parsedSteps = Number.parseInt(editMaxChainSteps, 10);
    if (!Number.isFinite(parsedSteps) || parsedSteps < 1 || parsedSteps > 50) {
      setErrorMessage('Max chain steps must be between 1 and 50.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await autoExecApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        executionMode: editExecutionMode,
        maxChainSteps: parsedSteps,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated autonomous NL workflow "${item.workflowName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update autonomous NL workflow.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: AutoExecRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await autoExecApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted autonomous NL workflow "${item.workflowName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete autonomous NL workflow.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r80-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r80-heading" className="text-lg font-semibold text-slate-900">
            R43-F80 — Autonomous Natural-Language AI Execution
          </h2>
          <p className="font-mono text-xs text-slate-500">{R80_ENDPOINT}</p>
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
        aria-label="Create autonomous natural-language AI workflow"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r80-workflow-name" className="block text-xs font-semibold text-slate-700">
            Workflow Name
          </label>
          <input
            id="r80-workflow-name"
            type="text"
            required
            value={workflowName}
            onChange={(e) => setWorkflowName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r80-execution-mode" className="block text-xs font-semibold text-slate-700">
            Execution Mode
          </label>
          <select
            id="r80-execution-mode"
            value={executionMode}
            onChange={(e) => setExecutionMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {EXECUTION_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r80-safety-policy" className="block text-xs font-semibold text-slate-700">
            Safety Policy Tier
          </label>
          <select
            id="r80-safety-policy"
            value={safetyPolicyTier}
            onChange={(e) => setSafetyPolicyTier(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SAFETY_POLICY_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r80-max-chain-steps" className="block text-xs font-semibold text-slate-700">
            Max Chain Steps
          </label>
          <input
            id="r80-max-chain-steps"
            type="number"
            min={1}
            max={50}
            step={1}
            value={maxChainSteps}
            onChange={(e) => setMaxChainSteps(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r80-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r80-status"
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
              checked={requireHumanCheckpoint}
              onChange={(e) => setRequireHumanCheckpoint(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Require Human Checkpoint
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={emitSignedAuditLog}
              onChange={(e) => setEmitSignedAuditLog(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Emit Signed Audit Log
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create NL Workflow'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Workflow</th>
              <th className="px-4 py-3">Mode</th>
              <th className="px-4 py-3">Safety Tier</th>
              <th className="px-4 py-3">Steps</th>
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
                    ? 'Loading autonomous NL workflows...'
                    : 'No autonomous NL workflows found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.workflowName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit execution mode for ${item.workflowName}`}
                          value={editExecutionMode}
                          onChange={(e) => setEditExecutionMode(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {EXECUTION_MODE_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.executionMode
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.safetyPolicyTier}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max chain steps for ${item.workflowName}`}
                          type="number"
                          min={1}
                          max={50}
                          value={editMaxChainSteps}
                          onChange={(e) => setEditMaxChainSteps(e.target.value)}
                          className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.maxChainSteps} steps`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.requireHumanCheckpoint ? 'Checkpoint' : 'Auto'} ·{' '}
                      {item.emitSignedAuditLog ? 'SignedAudit' : 'StandardLog'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.workflowName}`}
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
