import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch6AuthConfig,
  Batch6UiState,
  batch6Fetch,
  extractCollection,
  getUiStateBadgeClasses,
  isBatch6ApiError,
} from './batch6Api';

const BASE_URL = '/api/v2/rj_stirling_pdf/r25-branded-email-edge-inbound-reply-pipe';

export interface EmailEdgeRecord {
  id: string;
  version?: number;
  fromAddress: string;
  toAddress: string;
  subject: string;
  templateKey: string;
  bodyText?: string;
  status: string;
  createdAt?: string;
  updatedAt?: string;
}

interface R26EmailEdgePanelProps {
  auth: Batch6AuthConfig;
}

const STATUS_OPTIONS = ['QUEUED', 'SENT', 'DELIVERED', 'BOUNCED', 'REPLIED', 'ARCHIVED'];

export default function R26EmailEdgePanel({ auth }: R26EmailEdgePanelProps) {
  const [records, setRecords] = useState<EmailEdgeRecord[]>([]);
  const [uiState, setUiState] = useState<Batch6UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading email edge records...');
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);

  const [fromAddress, setFromAddress] = useState<string>('noreply@acme.example');
  const [toAddress, setToAddress] = useState<string>('');
  const [subject, setSubject] = useState<string>('');
  const [templateKey, setTemplateKey] = useState<string>('branded-welcome-v1');
  const [bodyText, setBodyText] = useState<string>('');

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStatus, setEditStatus] = useState<string>('DELIVERED');
  const [editVersion, setEditVersion] = useState<number>(1);

  const loadRecords = useCallback(async () => {
    setUiState('loading');
    setStatusMessage('Fetching branded email edge records...');
    try {
      const res = await batch6Fetch<unknown>(BASE_URL, auth, { method: 'GET' });
      const items = extractCollection<EmailEdgeRecord>(res.data);
      setRecords(items);
      setLastCorrelationId(res.correlationId);
      if (res.degraded) {
        setUiState('degraded');
        setStatusMessage('Loaded in degraded mode; inbound reply pipe may experience latency.');
      } else if (items.length === 0) {
        setUiState('empty');
        setStatusMessage('No branded email edge records found for this tenant.');
      } else {
        setUiState('active');
        setStatusMessage(`Loaded ${items.length} email edge record(s).`);
      }
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to load email edge records.');
      }
    }
  }, [auth]);

  useEffect(() => {
    void loadRecords();
  }, [loadRecords]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage('Dispatching branded email...');
    try {
      const res = await batch6Fetch<EmailEdgeRecord>(BASE_URL, auth, {
        method: 'POST',
        body: {
          fromAddress: fromAddress.trim(),
          toAddress: toAddress.trim(),
          subject: subject.trim(),
          templateKey: templateKey.trim(),
          bodyText: bodyText.trim(),
        },
      });
      setLastCorrelationId(res.correlationId);
      setToAddress('');
      setSubject('');
      setBodyText('');
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(
        res.degraded
          ? 'Email created, but delivery edge reported degraded status.'
          : 'Branded email record created successfully.',
      );
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to create email edge record.');
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const startEdit = (record: EmailEdgeRecord) => {
    setEditingId(String(record.id));
    setEditStatus(record.status || 'DELIVERED');
    setEditVersion(typeof record.version === 'number' ? record.version : 1);
  };

  const handleUpdate = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Updating record ${id}...`);
    try {
      const res = await batch6Fetch<EmailEdgeRecord>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: editVersion,
            status: editStatus,
          },
        },
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Updated email edge record ${id} to ${editStatus}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to update record ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleDelete = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Deleting record ${id}...`);
    try {
      const res = await batch6Fetch<void>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        { method: 'DELETE' },
      );
      setLastCorrelationId(res.correlationId);
      if (editingId === id) {
        setEditingId(null);
      }
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Deleted email edge record ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to delete record ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <section
      aria-labelledby="r26-heading"
      aria-busy={uiState === 'loading'}
      data-ui-state={uiState}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r26-heading" className="text-lg font-semibold text-slate-900">
            R43-F26: Branded Email Edge &amp; Inbound Reply Pipe
          </h2>
          <p className="text-sm text-slate-600">
            Manage outbound branded email dispatches, reply routing, and delivery states.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold uppercase tracking-wide ${getUiStateBadgeClasses(uiState)}`}
          >
            {uiState}
          </span>
          <button
            type="button"
            onClick={() => void loadRecords()}
            disabled={uiState === 'loading' || isSubmitting}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </header>

      <div
        role={uiState === 'error' ? 'alert' : 'status'}
        aria-live="polite"
        className={`rounded-lg border px-4 py-3 text-sm ${getUiStateBadgeClasses(uiState)}`}
      >
        <div className="flex flex-wrap items-center justify-between gap-2">
          <span>{statusMessage}</span>
          {lastCorrelationId && (
            <span className="font-mono text-xs opacity-80">
              Correlation: {lastCorrelationId}
            </span>
          )}
        </div>
      </div>

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create branded email edge record"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r26-from" className="block text-xs font-semibold text-slate-700">
            From Address
          </label>
          <input
            id="r26-from"
            type="email"
            required
            value={fromAddress}
            onChange={(e) => setFromAddress(e.target.value)}
            placeholder="noreply@brand.com"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r26-to" className="block text-xs font-semibold text-slate-700">
            To Address
          </label>
          <input
            id="r26-to"
            type="email"
            required
            value={toAddress}
            onChange={(e) => setToAddress(e.target.value)}
            placeholder="customer@example.com"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r26-subject" className="block text-xs font-semibold text-slate-700">
            Subject
          </label>
          <input
            id="r26-subject"
            type="text"
            required
            value={subject}
            onChange={(e) => setSubject(e.target.value)}
            placeholder="Your PDF document is ready"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r26-template" className="block text-xs font-semibold text-slate-700">
            Template Key
          </label>
          <input
            id="r26-template"
            type="text"
            required
            value={templateKey}
            onChange={(e) => setTemplateKey(e.target.value)}
            placeholder="branded-welcome-v1"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r26-body" className="block text-xs font-semibold text-slate-700">
            Body Text
          </label>
          <textarea
            id="r26-body"
            rows={3}
            required
            value={bodyText}
            onChange={(e) => setBodyText(e.target.value)}
            placeholder="Enter plain-text email body or reply pipe message..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2 flex justify-end">
          <button
            type="submit"
            disabled={isSubmitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {isSubmitting ? 'Sending...' : 'Create Email Dispatch'}
          </button>
        </div>
      </form>

      <div aria-label="Email edge records list" className="overflow-x-auto">
        {records.length === 0 ? (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            {uiState === 'loading'
              ? 'Loading email edge records...'
              : 'No email dispatches yet. Create one using the form above.'}
          </p>
        ) : (
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Route</th>
                <th scope="col" className="px-3 py-2">Subject &amp; Template</th>
                <th scope="col" className="px-3 py-2">Status / Version</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {records.map((rec) => {
                const idStr = String(rec.id);
                const isEditing = editingId === idStr;
                return (
                  <tr key={idStr} className="hover:bg-slate-50">
                    <td className="px-3 py-3 align-top">
                      <div className="font-medium text-slate-900">{rec.fromAddress}</div>
                      <div className="text-xs text-slate-500">To: {rec.toAddress}</div>
                    </td>
                    <td className="px-3 py-3 align-top">
                      <div className="font-medium text-slate-900">{rec.subject}</div>
                      <div className="font-mono text-xs text-slate-500">{rec.templateKey}</div>
                      {rec.bodyText && (
                        <p className="mt-1 max-w-md truncate text-xs text-slate-600">
                          {rec.bodyText}
                        </p>
                      )}
                    </td>
                    <td className="px-3 py-3 align-top">
                      {isEditing ? (
                        <div className="flex flex-col gap-2">
                          <label className="sr-only" htmlFor={`r26-edit-status-${idStr}`}>
                            Status
                          </label>
                          <select
                            id={`r26-edit-status-${idStr}`}
                            value={editStatus}
                            onChange={(e) => setEditStatus(e.target.value)}
                            className="rounded border border-slate-300 px-2 py-1 text-xs"
                          >
                            {STATUS_OPTIONS.map((st) => (
                              <option key={st} value={st}>
                                {st}
                              </option>
                            ))}
                          </select>
                          <label className="text-xs text-slate-600">
                            Expected Version:
                            <input
                              type="number"
                              min={0}
                              value={editVersion}
                              onChange={(e) =>
                                setEditVersion(Number.parseInt(e.target.value, 10) || 0)
                              }
                              className="ml-1 w-16 rounded border border-slate-300 px-1.5 py-0.5 text-xs"
                            />
                          </label>
                        </div>
                      ) : (
                        <div>
                          <span className="inline-flex rounded-full bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-800">
                            {rec.status}
                          </span>
                          <div className="mt-1 text-xs text-slate-500">
                            v{rec.version ?? 1}
                          </div>
                        </div>
                      )}
                    </td>
                    <td className="px-3 py-3 align-top text-right">
                      <div className="flex justify-end gap-2">
                        {isEditing ? (
                          <>
                            <button
                              type="button"
                              disabled={isSubmitting}
                              onClick={() => void handleUpdate(idStr)}
                              className="rounded bg-emerald-600 px-2.5 py-1 text-xs font-semibold text-white hover:bg-emerald-700 disabled:opacity-50"
                            >
                              Save
                            </button>
                            <button
                              type="button"
                              onClick={() => setEditingId(null)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100"
                            >
                              Cancel
                            </button>
                          </>
                        ) : (
                          <>
                            <button
                              type="button"
                              onClick={() => startEdit(rec)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100"
                            >
                              Edit
                            </button>
                            <button
                              type="button"
                              disabled={isSubmitting}
                              onClick={() => void handleDelete(idStr)}
                              className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                            >
                              Delete
                            </button>
                          </>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </div>
    </section>
  );
}
