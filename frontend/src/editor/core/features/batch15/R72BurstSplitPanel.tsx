import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch15AuthConfig,
  Batch15UiState,
  Batch15UsageMetrics,
  BurstSplitRecord,
  R72_ENDPOINT,
  burstSplitApi,
  getUiStateBadgeClasses,
  isBatch15ApiError,
} from './batch15Api';

interface R72BurstSplitPanelProps {
  auth: Batch15AuthConfig;
}

const SPLIT_STRATEGY_OPTIONS = [
  'INVOICE_NUMBER_REGEX',
  'CHECK_MICR_BOUNDARY',
  'BARCODE_SEPARATOR',
  'FIXED_PAGE_INTERVAL',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R72BurstSplitPanel({ auth }: R72BurstSplitPanelProps) {
  const [items, setItems] = useState<BurstSplitRecord[]>([]);
  const [usage, setUsage] = useState<Batch15UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch15UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [ruleName, setRuleName] = useState<string>('ap-invoice-burst-rule');
  const [splitStrategy, setSplitStrategy] = useState<string>('INVOICE_NUMBER_REGEX');
  const [delimiterPattern, setDelimiterPattern] = useState<string>('INV-[0-9]{6}');
  const [maxPagesPerBurst, setMaxPagesPerBurst] = useState<string>('10');
  const [extractMetadataJson, setExtractMetadataJson] = useState<boolean>(true);
  const [preserveMicrFont, setPreserveMicrFont] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editSplitStrategy, setEditSplitStrategy] = useState<string>('INVOICE_NUMBER_REGEX');
  const [editMaxPagesPerBurst, setEditMaxPagesPerBurst] = useState<string>('10');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await burstSplitApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Burst splitter service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch15ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load burst splitter rules.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await burstSplitApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch15ApiError(err)) {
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
    const parsedMaxPages = Number.parseInt(maxPagesPerBurst, 10);

    if (!ruleName.trim()) {
      setErrorMessage('Rule name is required.');
      setUiState('error');
      return;
    }
    if (!delimiterPattern.trim()) {
      setErrorMessage('Delimiter pattern is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedMaxPages) || parsedMaxPages < 1 || parsedMaxPages > 500) {
      setErrorMessage('Max pages per burst must be between 1 and 500.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await burstSplitApi.create(auth, {
        ruleName: ruleName.trim(),
        splitStrategy,
        delimiterPattern: delimiterPattern.trim(),
        maxPagesPerBurst: parsedMaxPages,
        extractMetadataJson,
        preserveMicrFont,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created burst splitter rule "${ruleName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create burst splitter rule.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: BurstSplitRecord) => {
    setEditingId(item.id);
    setEditSplitStrategy(item.splitStrategy || 'INVOICE_NUMBER_REGEX');
    setEditMaxPagesPerBurst(String(item.maxPagesPerBurst ?? 10));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: BurstSplitRecord) => {
    const parsedMaxPages = Number.parseInt(editMaxPagesPerBurst, 10);
    if (!Number.isFinite(parsedMaxPages) || parsedMaxPages < 1 || parsedMaxPages > 500) {
      setErrorMessage('Max pages per burst must be between 1 and 500.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await burstSplitApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        splitStrategy: editSplitStrategy,
        maxPagesPerBurst: parsedMaxPages,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated burst rule "${item.ruleName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update burst splitter rule.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: BurstSplitRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await burstSplitApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted burst rule "${item.ruleName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete burst splitter rule.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r72-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r72-heading" className="text-lg font-semibold text-slate-900">
            R43-F72 — Automated Invoice/Check Burst Splitter
          </h2>
          <p className="font-mono text-xs text-slate-500">{R72_ENDPOINT}</p>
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
        aria-label="Create burst splitter rule"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r72-rule-name" className="block text-xs font-semibold text-slate-700">
            Rule Name
          </label>
          <input
            id="r72-rule-name"
            type="text"
            required
            value={ruleName}
            onChange={(e) => setRuleName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r72-split-strategy" className="block text-xs font-semibold text-slate-700">
            Split Strategy
          </label>
          <select
            id="r72-split-strategy"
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
          <label htmlFor="r72-delimiter" className="block text-xs font-semibold text-slate-700">
            Delimiter Pattern
          </label>
          <input
            id="r72-delimiter"
            type="text"
            required
            value={delimiterPattern}
            onChange={(e) => setDelimiterPattern(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r72-max-pages" className="block text-xs font-semibold text-slate-700">
            Max Pages Per Burst
          </label>
          <input
            id="r72-max-pages"
            type="number"
            min={1}
            max={500}
            value={maxPagesPerBurst}
            onChange={(e) => setMaxPagesPerBurst(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r72-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r72-status"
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
              checked={extractMetadataJson}
              onChange={(e) => setExtractMetadataJson(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Extract Metadata JSON
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={preserveMicrFont}
              onChange={(e) => setPreserveMicrFont(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Preserve MICR Font
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Burst Rule'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Rule</th>
              <th className="px-4 py-3">Strategy</th>
              <th className="px-4 py-3">Delimiter</th>
              <th className="px-4 py-3">Max Pages</th>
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
                    ? 'Loading burst splitter rules...'
                    : 'No burst splitter rules found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.ruleName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit split strategy for ${item.ruleName}`}
                          value={editSplitStrategy}
                          onChange={(e) => setEditSplitStrategy(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {SPLIT_STRATEGY_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.splitStrategy
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.delimiterPattern}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max pages for ${item.ruleName}`}
                          type="number"
                          min={1}
                          max={500}
                          value={editMaxPagesPerBurst}
                          onChange={(e) => setEditMaxPagesPerBurst(e.target.value)}
                          className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.maxPagesPerBurst} pp`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.extractMetadataJson ? 'JSONMeta' : 'NoMeta'} ·{' '}
                      {item.preserveMicrFont ? 'MICR' : 'NoMICR'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.ruleName}`}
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
