import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch3Fetch,
  extractListItems,
  formatErrorMessage,
  safeJsonParse,
  uiStateBadgeClasses,
  type Batch3AuthConfig,
  type PanelUiState,
} from './batch3Api';

const BASE_PATH = '/api/v2/rj_stirling_pdf/r03-cloudevents-durable-workflow-bridge';

export interface CloudEventOutboxRecord {
  id: string;
  version?: number;
  source: string;
  subject: string;
  targetUrl: string;
  payload?: Record<string, unknown>;
  status?: string;
  outcome?: 'DELIVERED' | 'FAILED' | string;
  detail?: string;
  attemptCount?: number;
}

interface R03CloudEventsPanelProps {
  auth: Batch3AuthConfig;
}

export default function R03CloudEventsPanel({ auth }: R03CloudEventsPanelProps) {
  const [events, setEvents] = useState<CloudEventOutboxRecord[]>([]);
  const [uiState, setUiState] = useState<PanelUiState>('loading');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [source, setSource] = useState('/stirling/pdf-workflow');
  const [subject, setSubject] = useState('document.ocr.completed');
  const [targetUrl, setTargetUrl] = useState('https://webhooks.example.internal/cloudevents');
  const [payloadJson, setPayloadJson] = useState('{"documentId":"doc-1042","pages":12}');

  // Outcome update state
  const [updatingId, setUpdatingId] = useState<string | null>(null);
  const [outcomeValue, setOutcomeValue] = useState<'DELIVERED' | 'FAILED'>('DELIVERED');
  const [outcomeDetail, setOutcomeDetail] = useState('200 OK acknowledged by downstream receiver');

  const computeListState = useCallback((items: CloudEventOutboxRecord[], wasMutation = false): PanelUiState => {
    if (items.length === 0) {
      return 'empty';
    }
    const hasDegraded = items.some((item) => {
      const stateUpper = (item.status ?? item.outcome ?? '').toUpperCase();
      return stateUpper === 'FAILED' || stateUpper === 'DEAD_LETTER' || stateUpper === 'RETRYING';
    });
    if (hasDegraded) {
      return 'degraded';
    }
    return wasMutation ? 'success' : 'active';
  }, []);

  const fetchEvents = useCallback(
    async (afterMutation = false) => {
      setUiState('loading');
      setErrorMessage(null);
      try {
        const raw = await batch3Fetch<unknown>(BASE_PATH, auth, { method: 'GET' });
        const list = extractListItems<CloudEventOutboxRecord>(raw);
        setEvents(list);
        setUiState(computeListState(list, afterMutation));
      } catch (err) {
        setErrorMessage(formatErrorMessage(err));
        setUiState('error');
      }
    },
    [auth, computeListState],
  );

  useEffect(() => {
    void fetchEvents(false);
  }, [fetchEvents]);

  const handleCreate = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setErrorMessage(null);
    setStatusMessage(null);

    const parsedPayload = safeJsonParse<Record<string, unknown>>(payloadJson, {});
    if (!parsedPayload.ok) {
      setErrorMessage(`Invalid payload JSON: ${parsedPayload.error}`);
      setUiState('error');
      return;
    }

    setSubmitting(true);
    try {
      await batch3Fetch<CloudEventOutboxRecord>(BASE_PATH, auth, {
        method: 'POST',
        body: {
          source: source.trim(),
          subject: subject.trim(),
          targetUrl: targetUrl.trim(),
          payload: parsedPayload.value,
        },
      });
      setStatusMessage(`Enqueued CloudEvent "${subject.trim()}" to outbox.`);
      await fetchEvents(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleUpdateOutcome = async (item: CloudEventOutboxRecord) => {
    setBusyId(item.id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<CloudEventOutboxRecord>(`${BASE_PATH}/${encodeURIComponent(item.id)}`, auth, {
        method: 'PATCH',
        body: {
          expectedVersion: item.version ?? 1,
          outcome: outcomeValue,
          detail: outcomeDetail.trim(),
        },
      });
      setUpdatingId(null);
      setStatusMessage(`Recorded ${outcomeValue} outcome for outbox event ${item.id}.`);
      await fetchEvents(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<void>(`${BASE_PATH}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setStatusMessage(`Deleted CloudEvent outbox record ${id}.`);
      await fetchEvents(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      role="region"
      aria-labelledby="r03-cloudevents-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r03-cloudevents-heading" className="text-lg font-semibold text-slate-900">
            R43-F13 · R03 CloudEvents &amp; Durable Workflow Bridge
          </h2>
          <p className="text-sm text-slate-600">
            Publish durable CloudEvents to the transactional outbox and record delivery outcomes.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold uppercase tracking-wide ${uiStateBadgeClasses(uiState)}`}
          >
            State: {uiState}
          </span>
          <button
            type="button"
            onClick={() => void fetchEvents(false)}
            disabled={uiState === 'loading'}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </div>

      {errorMessage && (
        <div role="alert" className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800">
          {errorMessage}
        </div>
      )}

      {statusMessage && !errorMessage && (
        <div
          aria-live="polite"
          className="rounded-lg border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800"
        >
          {statusMessage}
        </div>
      )}

      {uiState === 'degraded' && (
        <div role="alert" className="rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-sm text-amber-900">
          Delivery degradation detected: one or more outbox events are marked FAILED or retrying.
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Enqueue CloudEvent"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r03-source" className="block text-xs font-medium text-slate-700">
            Event Source
          </label>
          <input
            id="r03-source"
            type="text"
            required
            value={source}
            onChange={(e) => setSource(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r03-subject" className="block text-xs font-medium text-slate-700">
            Subject
          </label>
          <input
            id="r03-subject"
            type="text"
            required
            value={subject}
            onChange={(e) => setSubject(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r03-target-url" className="block text-xs font-medium text-slate-700">
            Target URL
          </label>
          <input
            id="r03-target-url"
            type="url"
            required
            value={targetUrl}
            onChange={(e) => setTargetUrl(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-3">
          <label htmlFor="r03-payload" className="block text-xs font-medium text-slate-700">
            CloudEvent Payload (JSON)
          </label>
          <textarea
            id="r03-payload"
            rows={2}
            value={payloadJson}
            onChange={(e) => setPayloadJson(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>
        <div className="md:col-span-3 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Publishing...' : 'Publish CloudEvent'}
          </button>
        </div>
      </form>

      <div aria-live="polite" className="space-y-3">
        {uiState === 'loading' && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 p-4 text-sm text-blue-700">
            Loading CloudEvents outbox...
          </p>
        )}

        {uiState === 'empty' && (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            No CloudEvents in the durable outbox.
          </p>
        )}

        {events.length > 0 && (
          <div className="space-y-3">
            {events.map((item) => {
              const isUpdating = updatingId === item.id;
              const badge = item.status ?? item.outcome ?? 'PENDING';
              return (
                <article key={item.id} className="rounded-lg border border-slate-200 p-4">
                  <div className="flex flex-wrap items-start justify-between gap-3">
                    <div>
                      <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-sm font-semibold text-slate-900">{item.subject}</h3>
                        <span className="rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                          {item.source}
                        </span>
                        <span className="rounded bg-indigo-50 px-2 py-0.5 text-xs font-medium text-indigo-700">
                          {badge}
                        </span>
                        <span className="text-xs text-slate-500">v{item.version ?? 1}</span>
                      </div>
                      <p className="mt-1 text-xs text-slate-500">
                        ID: {item.id} · Target: {item.targetUrl}
                      </p>
                      {item.payload && (
                        <pre className="mt-2 overflow-x-auto rounded bg-slate-50 p-2 text-xs text-slate-700">
                          {JSON.stringify(item.payload)}
                        </pre>
                      )}
                      {item.detail && <p className="mt-1 text-xs text-slate-600">Detail: {item.detail}</p>}
                    </div>

                    <div className="flex items-center gap-2">
                      <button
                        type="button"
                        onClick={() => {
                          setUpdatingId(isUpdating ? null : item.id);
                          setOutcomeValue('DELIVERED');
                        }}
                        className="rounded border border-indigo-200 bg-indigo-50 px-2.5 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100"
                      >
                        {isUpdating ? 'Close' : 'Record Outcome'}
                      </button>
                      <button
                        type="button"
                        disabled={busyId === item.id}
                        onClick={() => void handleDelete(item.id)}
                        className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                      >
                        Delete
                      </button>
                    </div>
                  </div>

                  {isUpdating && (
                    <div className="mt-4 grid grid-cols-1 gap-3 border-t border-slate-100 pt-3 md:grid-cols-3">
                      <div>
                        <label
                          htmlFor={`r03-outcome-${item.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Delivery Outcome
                        </label>
                        <select
                          id={`r03-outcome-${item.id}`}
                          value={outcomeValue}
                          onChange={(e) => setOutcomeValue(e.target.value as 'DELIVERED' | 'FAILED')}
                          className="mt-1 w-full rounded border border-slate-300 bg-white px-2.5 py-1.5 text-xs"
                        >
                          <option value="DELIVERED">DELIVERED</option>
                          <option value="FAILED">FAILED</option>
                        </select>
                      </div>
                      <div className="md:col-span-2">
                        <label
                          htmlFor={`r03-detail-${item.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Delivery Detail
                        </label>
                        <div className="mt-1 flex gap-2">
                          <input
                            id={`r03-detail-${item.id}`}
                            type="text"
                            value={outcomeDetail}
                            onChange={(e) => setOutcomeDetail(e.target.value)}
                            className="flex-1 rounded border border-slate-300 px-2.5 py-1.5 text-xs"
                          />
                          <button
                            type="button"
                            disabled={busyId === item.id}
                            onClick={() => void handleUpdateOutcome(item)}
                            className="rounded bg-emerald-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
                          >
                            Save Outcome
                          </button>
                        </div>
                      </div>
                    </div>
                  )}
                </article>
              );
            })}
          </div>
        )}
      </div>
    </section>
  );
}
