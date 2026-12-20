import React, { useCallback, useEffect, useState } from 'react';
import {
  AiWeightsRecord,
  Batch16AuthConfig,
  Batch16UiState,
  Batch16UsageMetrics,
  R79_ENDPOINT,
  aiWeightsApi,
  getUiStateBadgeClasses,
  isBatch16ApiError,
} from './batch16Api';

interface R79AiWeightsPanelProps {
  auth: Batch16AuthConfig;
}

const LICENSE_CLASS_OPTIONS = ['APACHE_2_0', 'MIT', 'BSD_3_CLAUSE', 'OPENRAIL_M', 'CUSTOM_RESEARCH'];
const QUANTIZATION_OPTIONS = ['GGUF_Q4_K_M', 'GGUF_Q8_0', 'AWQ_INT4', 'FP16_SAFE_TENSORS', 'ONNX_INT8'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R79AiWeightsPanel({ auth }: R79AiWeightsPanelProps) {
  const [items, setItems] = useState<AiWeightsRecord[]>([]);
  const [usage, setUsage] = useState<Batch16UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch16UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [modelName, setModelName] = useState<string>('doc-layout-vision-8b');
  const [licenseClass, setLicenseClass] = useState<string>('APACHE_2_0');
  const [quantizationFormat, setQuantizationFormat] = useState<string>('GGUF_Q4_K_M');
  const [contextWindowK, setContextWindowK] = useState<string>('32');
  const [localInferenceVerified, setLocalInferenceVerified] = useState<boolean>(true);
  const [allowBenchmarkTelemetry, setAllowBenchmarkTelemetry] = useState<boolean>(false);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editQuantizationFormat, setEditQuantizationFormat] = useState<string>('GGUF_Q4_K_M');
  const [editContextWindowK, setEditContextWindowK] = useState<string>('32');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await aiWeightsApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Open-weight AI model research responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load open-weight AI models.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await aiWeightsApi.getUsage(auth);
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
    const parsedCtx = Number.parseInt(contextWindowK, 10);

    if (!modelName.trim()) {
      setErrorMessage('Model name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedCtx) || parsedCtx < 1 || parsedCtx > 1024) {
      setErrorMessage('Context window (K tokens) must be between 1 and 1024.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await aiWeightsApi.create(auth, {
        modelName: modelName.trim(),
        licenseClass,
        quantizationFormat,
        contextWindowK: parsedCtx,
        localInferenceVerified,
        allowBenchmarkTelemetry,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created AI model entry "${modelName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create AI model entry.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AiWeightsRecord) => {
    setEditingId(item.id);
    setEditQuantizationFormat(item.quantizationFormat || 'GGUF_Q4_K_M');
    setEditContextWindowK(String(item.contextWindowK ?? 32));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: AiWeightsRecord) => {
    const parsedCtx = Number.parseInt(editContextWindowK, 10);
    if (!Number.isFinite(parsedCtx) || parsedCtx < 1 || parsedCtx > 1024) {
      setErrorMessage('Context window (K tokens) must be between 1 and 1024.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await aiWeightsApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        quantizationFormat: editQuantizationFormat,
        contextWindowK: parsedCtx,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated AI model "${item.modelName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update AI model entry.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: AiWeightsRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await aiWeightsApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted AI model "${item.modelName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete AI model entry.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r79-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r79-heading" className="text-lg font-semibold text-slate-900">
            R43-F79 — Open-Weight AI Model Research
          </h2>
          <p className="font-mono text-xs text-slate-500">{R79_ENDPOINT}</p>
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
        aria-label="Create open-weight AI model research entry"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r79-model-name" className="block text-xs font-semibold text-slate-700">
            Model Name
          </label>
          <input
            id="r79-model-name"
            type="text"
            required
            value={modelName}
            onChange={(e) => setModelName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r79-license-class" className="block text-xs font-semibold text-slate-700">
            License Class
          </label>
          <select
            id="r79-license-class"
            value={licenseClass}
            onChange={(e) => setLicenseClass(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {LICENSE_CLASS_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r79-quant-format" className="block text-xs font-semibold text-slate-700">
            Quantization Format
          </label>
          <select
            id="r79-quant-format"
            value={quantizationFormat}
            onChange={(e) => setQuantizationFormat(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {QUANTIZATION_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r79-context-window" className="block text-xs font-semibold text-slate-700">
            Context Window (K Tokens)
          </label>
          <input
            id="r79-context-window"
            type="number"
            min={1}
            max={1024}
            step={1}
            value={contextWindowK}
            onChange={(e) => setContextWindowK(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r79-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r79-status"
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
              checked={localInferenceVerified}
              onChange={(e) => setLocalInferenceVerified(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Local Inference Verified
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={allowBenchmarkTelemetry}
              onChange={(e) => setAllowBenchmarkTelemetry(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Allow Benchmark Telemetry
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Model Entry'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Model</th>
              <th className="px-4 py-3">License</th>
              <th className="px-4 py-3">Quantization</th>
              <th className="px-4 py-3">Context</th>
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
                    ? 'Loading open-weight AI models...'
                    : 'No open-weight AI models found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.modelName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.licenseClass}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit quantization format for ${item.modelName}`}
                          value={editQuantizationFormat}
                          onChange={(e) => setEditQuantizationFormat(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {QUANTIZATION_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.quantizationFormat
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit context window for ${item.modelName}`}
                          type="number"
                          min={1}
                          max={1024}
                          value={editContextWindowK}
                          onChange={(e) => setEditContextWindowK(e.target.value)}
                          className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.contextWindowK}K`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.localInferenceVerified ? 'LocalVerified' : 'Unverified'} ·{' '}
                      {item.allowBenchmarkTelemetry ? 'TelemetryOn' : 'Private'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.modelName}`}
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
