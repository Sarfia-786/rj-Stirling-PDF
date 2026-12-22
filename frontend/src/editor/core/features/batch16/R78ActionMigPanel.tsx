import React, { useCallback, useEffect, useState } from 'react';
import {
  ActionMigRecord,
  Batch16AuthConfig,
  Batch16UiState,
  Batch16UsageMetrics,
  R78_ENDPOINT,
  actionMigApi,
  getUiStateBadgeClasses,
  isBatch16ApiError,
} from './batch16Api';

interface R78ActionMigPanelProps {
  auth: Batch16AuthConfig;
}

const SOURCE_VENDOR_OPTIONS = ['ADOBE_ACROBAT_DC', 'FOXIT_PHANTOM_PDF', 'NITRO_PRO', 'BLUEBEAM_REVU'];
const SEQUENCE_FORMAT_OPTIONS = ['SEQU_XML', 'FXA_JSON', 'BATCH_SCRIPT_JS', 'STIRLING_PIPELINE_YAML'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R78ActionMigPanel({ auth }: R78ActionMigPanelProps) {
  const [items, setItems] = useState<ActionMigRecord[]>([]);
  const [usage, setUsage] = useState<Batch16UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch16UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [migrationName, setMigrationName] = useState<string>('legal-redact-action-migrator');
  const [sourceVendor, setSourceVendor] = useState<string>('ADOBE_ACROBAT_DC');
  const [sequenceFormat, setSequenceFormat] = useState<string>('SEQU_XML');
  const [maxStepsPerAction, setMaxStepsPerAction] = useState<string>('25');
  const [strictParityCheck, setStrictParityCheck] = useState<boolean>(true);
  const [generateRollbackBundle, setGenerateRollbackBundle] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editSequenceFormat, setEditSequenceFormat] = useState<string>('SEQU_XML');
  const [editMaxStepsPerAction, setEditMaxStepsPerAction] = useState<string>('25');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await actionMigApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Action migrator responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load action migrator jobs.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await actionMigApi.getUsage(auth);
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
    const parsedSteps = Number.parseInt(maxStepsPerAction, 10);

    if (!migrationName.trim()) {
      setErrorMessage('Migration name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedSteps) || parsedSteps < 1 || parsedSteps > 200) {
      setErrorMessage('Max steps per action must be between 1 and 200.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await actionMigApi.create(auth, {
        migrationName: migrationName.trim(),
        sourceVendor,
        sequenceFormat,
        maxStepsPerAction: parsedSteps,
        strictParityCheck,
        generateRollbackBundle,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created action migration "${migrationName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create action migration.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: ActionMigRecord) => {
    setEditingId(item.id);
    setEditSequenceFormat(item.sequenceFormat || 'SEQU_XML');
    setEditMaxStepsPerAction(String(item.maxStepsPerAction ?? 25));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: ActionMigRecord) => {
    const parsedSteps = Number.parseInt(editMaxStepsPerAction, 10);
    if (!Number.isFinite(parsedSteps) || parsedSteps < 1 || parsedSteps > 200) {
      setErrorMessage('Max steps per action must be between 1 and 200.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await actionMigApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        sequenceFormat: editSequenceFormat,
        maxStepsPerAction: parsedSteps,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated action migration "${item.migrationName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update action migration.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: ActionMigRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await actionMigApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted action migration "${item.migrationName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete action migration.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r78-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r78-heading" className="text-lg font-semibold text-slate-900">
            R43-F78 — One-Click Adobe/Foxit Action Migrator
          </h2>
          <p className="font-mono text-xs text-slate-500">{R78_ENDPOINT}</p>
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
        aria-label="Create Adobe or Foxit action migration"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r78-migration-name" className="block text-xs font-semibold text-slate-700">
            Migration Name
          </label>
          <input
            id="r78-migration-name"
            type="text"
            required
            value={migrationName}
            onChange={(e) => setMigrationName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r78-source-vendor" className="block text-xs font-semibold text-slate-700">
            Source Vendor
          </label>
          <select
            id="r78-source-vendor"
            value={sourceVendor}
            onChange={(e) => setSourceVendor(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SOURCE_VENDOR_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r78-seq-format" className="block text-xs font-semibold text-slate-700">
            Sequence Format
          </label>
          <select
            id="r78-seq-format"
            value={sequenceFormat}
            onChange={(e) => setSequenceFormat(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SEQUENCE_FORMAT_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r78-max-steps" className="block text-xs font-semibold text-slate-700">
            Max Steps / Action
          </label>
          <input
            id="r78-max-steps"
            type="number"
            min={1}
            max={200}
            step={1}
            value={maxStepsPerAction}
            onChange={(e) => setMaxStepsPerAction(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r78-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r78-status"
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
              checked={strictParityCheck}
              onChange={(e) => setStrictParityCheck(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strict Parity Check
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={generateRollbackBundle}
              onChange={(e) => setGenerateRollbackBundle(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Generate Rollback Bundle
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Action Migration'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Migration</th>
              <th className="px-4 py-3">Vendor</th>
              <th className="px-4 py-3">Format</th>
              <th className="px-4 py-3">Max Steps</th>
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
                    ? 'Loading action migrations...'
                    : 'No action migrations found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.migrationName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.sourceVendor}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit sequence format for ${item.migrationName}`}
                          value={editSequenceFormat}
                          onChange={(e) => setEditSequenceFormat(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {SEQUENCE_FORMAT_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.sequenceFormat
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max steps for ${item.migrationName}`}
                          type="number"
                          min={1}
                          max={200}
                          value={editMaxStepsPerAction}
                          onChange={(e) => setEditMaxStepsPerAction(e.target.value)}
                          className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.maxStepsPerAction} steps`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.strictParityCheck ? 'StrictParity' : 'BestEffort'} ·{' '}
                      {item.generateRollbackBundle ? 'Rollback' : 'NoRollback'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.migrationName}`}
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
