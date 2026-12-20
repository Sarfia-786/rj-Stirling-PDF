import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch13AuthConfig,
  Batch13UiState,
  R61_ENDPOINT,
  WebhookPipelineRecord,
  getUiStateBadgeClasses,
  isBatch13ApiError,
  webhookPipelineApi,
} from './batch13Api';

interface R61WebhooksPanelProps {
  auth: Batch13AuthConfig;
}

const EVENT_FORMAT_OPTIONS = [
  'CLOUDEVENTS_1_0_JSON',
  'CLOUDEVENTS_1_0_BINARY',
  'WEBHOOK_HMAC_SHA256',
  'EVENTBRIDGE_ENVELOPE',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R61WebhooksPanel({ auth }: R61WebhooksPanelProps) {
  const [items, setItems] = useState<WebhookPipelineRecord[]>([]);
  const [uiState, setUiState] = useState<Batch13UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [pipelineName, setPipelineName] = useState<string>('pdf-events-prod');
  const [eventFormat, setEventFormat] = useState<string>('CLOUDEVENTS_1_0_JSON');
  const [targetEndpointUrl, setTargetEndpointUrl] = useState<string>(
    'https://hooks.example.com/stirling/events',
  );
  const [maxRetryAttempts, setMaxRetryAttempts] = useState<string>('5');
  const [deadLetterEnabled, setDeadLetterEnabled] = useState<boolean>(true);
  const [hmacSigningEnabled, setHmacSigningEnabled] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editEventFormat, setEditEventFormat] = useState<string>('CLOUDEVENTS_1_0_JSON');
  const [editMaxRetryAttempts, setEditMaxRetryAttempts] = useState<string>('5');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await webhookPipelineApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Webhook pipeline service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch13ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load webhook pipelines.',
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
    const parsedRetries = Number.parseInt(maxRetryAttempts, 10);

    if (!pipelineName.trim()) {
      setErrorMessage('Pipeline name is required.');
      setUiState('error');
      return;
    }
    if (!targetEndpointUrl.trim()) {
      setErrorMessage('Target endpoint URL is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedRetries) || parsedRetries < 1 || parsedRetries > 20) {
      setErrorMessage('Max retry attempts must be an integer between 1 and 20.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await webhookPipelineApi.create(auth, {
        pipelineName: pipelineName.trim(),
        eventFormat,
        targetEndpointUrl: targetEndpointUrl.trim(),
        maxRetryAttempts: parsedRetries,
        deadLetterEnabled,
        hmacSigningEnabled,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created webhook pipeline "${pipelineName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create webhook pipeline.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: WebhookPipelineRecord) => {
    setEditingId(item.id);
    setEditEventFormat(item.eventFormat || 'CLOUDEVENTS_1_0_JSON');
    setEditMaxRetryAttempts(String(item.maxRetryAttempts ?? 5));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: WebhookPipelineRecord) => {
    const parsedRetries = Number.parseInt(editMaxRetryAttempts, 10);
    if (!Number.isFinite(parsedRetries) || parsedRetries < 1 || parsedRetries > 20) {
      setErrorMessage('Max retry attempts must be an integer between 1 and 20.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await webhookPipelineApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        eventFormat: editEventFormat,
        maxRetryAttempts: parsedRetries,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated webhook pipeline "${item.pipelineName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update webhook pipeline.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: WebhookPipelineRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await webhookPipelineApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted webhook pipeline "${item.pipelineName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete webhook pipeline.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r61-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r61-heading" className="text-lg font-semibold text-slate-900">
            R43-F61 — R03 CloudEvents &amp; Webhook Pipeline
          </h2>
          <p className="font-mono text-xs text-slate-500">{R61_ENDPOINT}</p>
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
        aria-label="Create webhook pipeline"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r61-pipeline-name" className="block text-xs font-semibold text-slate-700">
            Pipeline Name
          </label>
          <input
            id="r61-pipeline-name"
            type="text"
            required
            value={pipelineName}
            onChange={(e) => setPipelineName(e.target.value)}
            placeholder="pdf-events-prod"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r61-event-format" className="block text-xs font-semibold text-slate-700">
            Event Format
          </label>
          <select
            id="r61-event-format"
            value={eventFormat}
            onChange={(e) => setEventFormat(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {EVENT_FORMAT_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r61-target-url" className="block text-xs font-semibold text-slate-700">
            Target Endpoint URL
          </label>
          <input
            id="r61-target-url"
            type="url"
            required
            value={targetEndpointUrl}
            onChange={(e) => setTargetEndpointUrl(e.target.value)}
            placeholder="https://hooks.example.com/stirling/events"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r61-max-retries" className="block text-xs font-semibold text-slate-700">
            Max Retry Attempts (1–20)
          </label>
          <input
            id="r61-max-retries"
            type="number"
            min={1}
            max={20}
            required
            value={maxRetryAttempts}
            onChange={(e) => setMaxRetryAttempts(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r61-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r61-status"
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

        <div className="flex flex-wrap items-center gap-6 md:col-span-2 md:justify-between">
          <div className="flex flex-wrap items-center gap-5">
            <label htmlFor="r61-dlq" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r61-dlq"
                type="checkbox"
                checked={deadLetterEnabled}
                onChange={(e) => setDeadLetterEnabled(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Enable Dead-Letter Queue
            </label>

            <label htmlFor="r61-hmac" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r61-hmac"
                type="checkbox"
                checked={hmacSigningEnabled}
                onChange={(e) => setHmacSigningEnabled(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Enable HMAC-SHA256 Signing
            </label>
          </div>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Pipeline'}
          </button>
        </div>
      </form>

      <div aria-label="Webhook pipelines list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading webhook pipelines...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No webhook pipelines configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Pipeline Name</th>
                  <th scope="col" className="px-4 py-3">Event Format</th>
                  <th scope="col" className="px-4 py-3">Max Retries</th>
                  <th scope="col" className="px-4 py-3">Endpoint &amp; Policies</th>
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
                        <div>{item.pipelineName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r61-edit-format-${item.id}`} className="sr-only">
                              Event format
                            </label>
                            <select
                              id={`r61-edit-format-${item.id}`}
                              value={editEventFormat}
                              onChange={(e) => setEditEventFormat(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {EVENT_FORMAT_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.eventFormat}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r61-edit-retries-${item.id}`} className="sr-only">
                              Max retry attempts
                            </label>
                            <input
                              id={`r61-edit-retries-${item.id}`}
                              type="number"
                              min={1}
                              max={20}
                              value={editMaxRetryAttempts}
                              onChange={(e) => setEditMaxRetryAttempts(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.maxRetryAttempts}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        <div className="max-w-xs truncate font-mono">{item.targetEndpointUrl}</div>
                        <div className="text-slate-500">
                          {item.deadLetterEnabled ? 'DLQ' : 'no-DLQ'}
                          {item.hmacSigningEnabled ? ' · HMAC' : ''}
                        </div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r61-edit-status-${item.id}`} className="sr-only">
                              Pipeline status
                            </label>
                            <select
                              id={`r61-edit-status-${item.id}`}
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
