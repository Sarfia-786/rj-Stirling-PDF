import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch14AuthConfig,
  Batch14UiState,
  Batch14UsageMetrics,
  EmlPackRecord,
  R67_ENDPOINT,
  emlPackApi,
  getUiStateBadgeClasses,
  isBatch14ApiError,
} from './batch14Api';

interface R67EmlPackPanelProps {
  auth: Batch14AuthConfig;
}

const SOURCE_FORMAT_OPTIONS = [
  'EML_RFC822_PORTFOLIO',
  'MSG_OUTLOOK_BUNDLE',
  'MBOX_THREAD_ARCHIVE',
  'PDF_PORTFOLIO_COLLECTION',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R67EmlPackPanel({ auth }: R67EmlPackPanelProps) {
  const [items, setItems] = useState<EmlPackRecord[]>([]);
  const [usage, setUsage] = useState<Batch14UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch14UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [packName, setPackName] = useState<string>('legal-discovery-eml-pack');
  const [sourceFormat, setSourceFormat] = useState<string>('EML_RFC822_PORTFOLIO');
  const [maxAttachments, setMaxAttachments] = useState<string>('50');
  const [includeHeadersCover, setIncludeHeadersCover] = useState<boolean>(true);
  const [embedOriginalEml, setEmbedOriginalEml] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editSourceFormat, setEditSourceFormat] = useState<string>('EML_RFC822_PORTFOLIO');
  const [editMaxAttachments, setEditMaxAttachments] = useState<string>('50');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await emlPackApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'EML pack service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch14ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(err instanceof Error ? err.message : 'Failed to load EML packs.');
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await emlPackApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch14ApiError(err)) {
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
    const parsedMax = Number.parseInt(maxAttachments, 10);

    if (!packName.trim()) {
      setErrorMessage('Pack name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedMax) || parsedMax < 1 || parsedMax > 500) {
      setErrorMessage('Max attachments must be an integer between 1 and 500.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await emlPackApi.create(auth, {
        packName: packName.trim(),
        sourceFormat,
        maxAttachments: parsedMax,
        includeHeadersCover,
        embedOriginalEml,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created EML pack "${packName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to create EML pack.');
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: EmlPackRecord) => {
    setEditingId(item.id);
    setEditSourceFormat(item.sourceFormat || 'EML_RFC822_PORTFOLIO');
    setEditMaxAttachments(String(item.maxAttachments ?? 50));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: EmlPackRecord) => {
    const parsedMax = Number.parseInt(editMaxAttachments, 10);
    if (!Number.isFinite(parsedMax) || parsedMax < 1 || parsedMax > 500) {
      setErrorMessage('Max attachments must be an integer between 1 and 500.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await emlPackApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        sourceFormat: editSourceFormat,
        maxAttachments: parsedMax,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated EML pack "${item.packName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to update EML pack.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: EmlPackRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await emlPackApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted EML pack "${item.packName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to delete EML pack.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r67-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r67-heading" className="text-lg font-semibold text-slate-900">
            R43-F67 — Portfolio Attachment &amp; Email EML Pack
          </h2>
          <p className="font-mono text-xs text-slate-500">{R67_ENDPOINT}</p>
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
        aria-label="Create EML pack configuration"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r67-pack-name" className="block text-xs font-semibold text-slate-700">
            Pack Name
          </label>
          <input
            id="r67-pack-name"
            type="text"
            required
            value={packName}
            onChange={(e) => setPackName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r67-source-format" className="block text-xs font-semibold text-slate-700">
            Source Format
          </label>
          <select
            id="r67-source-format"
            value={sourceFormat}
            onChange={(e) => setSourceFormat(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SOURCE_FORMAT_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r67-max-attachments" className="block text-xs font-semibold text-slate-700">
            Max Attachments
          </label>
          <input
            id="r67-max-attachments"
            type="number"
            min={1}
            max={500}
            value={maxAttachments}
            onChange={(e) => setMaxAttachments(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r67-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r67-status"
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

        <div className="flex flex-col justify-center gap-2 pt-4 md:col-span-2">
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={includeHeadersCover}
              onChange={(e) => setIncludeHeadersCover(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Include Email Headers Cover Sheet
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={embedOriginalEml}
              onChange={(e) => setEmbedOriginalEml(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed Original EML Payload
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create EML Pack'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Pack Name</th>
              <th className="px-4 py-3">Source Format</th>
              <th className="px-4 py-3">Max Attach</th>
              <th className="px-4 py-3">Options</th>
              <th className="px-4 py-3">Status</th>
              <th className="px-4 py-3">Ver</th>
              <th className="px-4 py-3 text-right">Actions</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-200 bg-white">
            {items.length === 0 ? (
              <tr>
                <td colSpan={7} className="px-4 py-8 text-center text-sm text-slate-500">
                  {uiState === 'loading'
                    ? 'Loading EML packs...'
                    : 'No EML packs found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.packName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit source format for ${item.packName}`}
                          value={editSourceFormat}
                          onChange={(e) => setEditSourceFormat(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {SOURCE_FORMAT_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.sourceFormat
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max attachments for ${item.packName}`}
                          type="number"
                          min={1}
                          max={500}
                          value={editMaxAttachments}
                          onChange={(e) => setEditMaxAttachments(e.target.value)}
                          className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        item.maxAttachments
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.includeHeadersCover ? 'HeadersCover' : 'NoCover'} ·{' '}
                      {item.embedOriginalEml ? 'EmbedEML' : 'AttachmentsOnly'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.packName}`}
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
