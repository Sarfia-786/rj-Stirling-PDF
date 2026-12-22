import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch10AuthConfig,
  Batch10UiState,
  IntakeGateRecord,
  R49_ENDPOINT,
  getUiStateBadgeClasses,
  intakeGateApi,
  isBatch10ApiError,
} from './batch10Api';

interface R49IntakeGatePanelProps {
  auth: Batch10AuthConfig;
}

const SPLIT_STRATEGY_OPTIONS = ['BARCODE_OR_BLANK', 'CLASSIFIER_BOUNDARY', 'FIXED_PAGE_COUNT', 'HYBRID_R01_R34'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R49IntakeGatePanel({ auth }: R49IntakeGatePanelProps) {
  const [items, setItems] = useState<IntakeGateRecord[]>([]);
  const [uiState, setUiState] = useState<Batch10UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [gateName, setGateName] = useState<string>('claims-intake-gate-01');
  const [splitStrategy, setSplitStrategy] = useState<string>('HYBRID_R01_R34');
  const [confidenceThreshold, setConfidenceThreshold] = useState<string>('0.92');
  const [quarantineOnFailure, setQuarantineOnFailure] = useState<boolean>(true);
  const [ocrPreflightEnabled, setOcrPreflightEnabled] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editSplitStrategy, setEditSplitStrategy] = useState<string>('HYBRID_R01_R34');
  const [editConfidenceThreshold, setEditConfidenceThreshold] = useState<string>('0.92');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await intakeGateApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Intake & split-boundary gate service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch10ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load intake & split-boundary gates.',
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
    const parsedThreshold = Number.parseFloat(confidenceThreshold);

    if (!gateName.trim()) {
      setErrorMessage('Gate name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedThreshold) || parsedThreshold < 0 || parsedThreshold > 1) {
      setErrorMessage('Confidence threshold must be a number between 0.0 and 1.0.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await intakeGateApi.create(auth, {
        gateName: gateName.trim(),
        splitStrategy,
        confidenceThreshold: parsedThreshold,
        quarantineOnFailure,
        ocrPreflightEnabled,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created intake & split-boundary gate "${gateName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create intake & split-boundary gate.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: IntakeGateRecord) => {
    setEditingId(item.id);
    setEditSplitStrategy(item.splitStrategy || 'HYBRID_R01_R34');
    setEditConfidenceThreshold(String(item.confidenceThreshold ?? 0.92));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: IntakeGateRecord) => {
    const parsedThreshold = Number.parseFloat(editConfidenceThreshold);
    if (!Number.isFinite(parsedThreshold) || parsedThreshold < 0 || parsedThreshold > 1) {
      setErrorMessage('Confidence threshold must be a number between 0.0 and 1.0.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await intakeGateApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        splitStrategy: editSplitStrategy,
        confidenceThreshold: parsedThreshold,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated intake gate "${item.gateName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update intake gate.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: IntakeGateRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await intakeGateApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted intake gate "${item.gateName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete intake gate.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r49-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r49-heading" className="text-lg font-semibold text-slate-900">
            R43-F49 — R01/R34 Intake &amp; Split-Boundary Gate
          </h2>
          <p className="font-mono text-xs text-slate-500">{R49_ENDPOINT}</p>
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
        aria-label="Create intake and split-boundary gate"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r49-gate-name" className="block text-xs font-semibold text-slate-700">
            Gate Name
          </label>
          <input
            id="r49-gate-name"
            type="text"
            required
            value={gateName}
            onChange={(e) => setGateName(e.target.value)}
            placeholder="claims-intake-gate-01"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r49-split-strategy" className="block text-xs font-semibold text-slate-700">
            Split Strategy
          </label>
          <select
            id="r49-split-strategy"
            value={splitStrategy}
            onChange={(e) => setSplitStrategy(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SPLIT_STRATEGY_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r49-confidence" className="block text-xs font-semibold text-slate-700">
            Confidence Threshold (0.0–1.0)
          </label>
          <input
            id="r49-confidence"
            type="number"
            step="0.01"
            min={0}
            max={1}
            required
            value={confidenceThreshold}
            onChange={(e) => setConfidenceThreshold(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r49-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r49-status"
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
          <label htmlFor="r49-quarantine" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r49-quarantine"
              type="checkbox"
              checked={quarantineOnFailure}
              onChange={(e) => setQuarantineOnFailure(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Quarantine on Failure
          </label>
          <label htmlFor="r49-ocr-preflight" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r49-ocr-preflight"
              type="checkbox"
              checked={ocrPreflightEnabled}
              onChange={(e) => setOcrPreflightEnabled(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            OCR Preflight Check
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Intake Gate'}
          </button>
        </div>
      </form>

      <div aria-label="Intake and split-boundary gates list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading intake &amp; split-boundary gates...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No intake &amp; split-boundary gates configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Gate Name</th>
                  <th scope="col" className="px-4 py-3">Split Strategy</th>
                  <th scope="col" className="px-4 py-3">Threshold</th>
                  <th scope="col" className="px-4 py-3">Safeguards</th>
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
                        <div>{item.gateName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r49-edit-strat-${item.id}`} className="sr-only">
                              Split strategy
                            </label>
                            <select
                              id={`r49-edit-strat-${item.id}`}
                              value={editSplitStrategy}
                              onChange={(e) => setEditSplitStrategy(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {SPLIT_STRATEGY_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.splitStrategy}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r49-edit-conf-${item.id}`} className="sr-only">
                              Confidence threshold
                            </label>
                            <input
                              id={`r49-edit-conf-${item.id}`}
                              type="number"
                              step="0.01"
                              min={0}
                              max={1}
                              value={editConfidenceThreshold}
                              onChange={(e) => setEditConfidenceThreshold(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.confidenceThreshold}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.quarantineOnFailure ? 'Quarantine' : 'Pass-through'}
                        {' · '}
                        {item.ocrPreflightEnabled ? 'OCR preflight' : 'No preflight'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r49-edit-status-${item.id}`} className="sr-only">
                              Gate status
                            </label>
                            <select
                              id={`r49-edit-status-${item.id}`}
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
