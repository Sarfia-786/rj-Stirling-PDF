import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch14AuthConfig,
  Batch14UiState,
  Batch14UsageMetrics,
  FontFlatRecord,
  R68_ENDPOINT,
  fontFlatApi,
  getUiStateBadgeClasses,
  isBatch14ApiError,
} from './batch14Api';

interface R68FontFlatPanelProps {
  auth: Batch14AuthConfig;
}

const FONT_STRATEGY_OPTIONS = [
  'SUBSET_AND_EMBED',
  'FULL_EMBED_ONLY',
  'CONVERT_ALL_TO_OUTLINES',
  'FLATTEN_TYPE3_FONTS',
];
const PDF_STANDARD_OPTIONS = ['PDF_A_2B', 'PDF_A_3B', 'PDF_X_4', 'PDF_2_0'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R68FontFlatPanel({ auth }: R68FontFlatPanelProps) {
  const [items, setItems] = useState<FontFlatRecord[]>([]);
  const [usage, setUsage] = useState<Batch14UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch14UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [policyName, setPolicyName] = useState<string>('archival-font-flattener');
  const [fontStrategy, setFontStrategy] = useState<string>('SUBSET_AND_EMBED');
  const [targetPdfStandard, setTargetPdfStandard] = useState<string>('PDF_A_2B');
  const [subsetMinGlyphs, setSubsetMinGlyphs] = useState<string>('10');
  const [embedBase14Fonts, setEmbedBase14Fonts] = useState<boolean>(true);
  const [convertToOutlines, setConvertToOutlines] = useState<boolean>(false);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editFontStrategy, setEditFontStrategy] = useState<string>('SUBSET_AND_EMBED');
  const [editTargetPdfStandard, setEditTargetPdfStandard] = useState<string>('PDF_A_2B');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await fontFlatApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Font flattener service responded in degraded mode; showing latest records.',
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
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load font flattener policies.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await fontFlatApi.getUsage(auth);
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
    const parsedGlyphs = Number.parseInt(subsetMinGlyphs, 10);

    if (!policyName.trim()) {
      setErrorMessage('Policy name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedGlyphs) || parsedGlyphs < 1 || parsedGlyphs > 5000) {
      setErrorMessage('Subset minimum glyphs must be an integer between 1 and 5000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await fontFlatApi.create(auth, {
        policyName: policyName.trim(),
        fontStrategy,
        targetPdfStandard,
        subsetMinGlyphs: parsedGlyphs,
        embedBase14Fonts,
        convertToOutlines,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created font flattener policy "${policyName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create font flattener policy.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: FontFlatRecord) => {
    setEditingId(item.id);
    setEditFontStrategy(item.fontStrategy || 'SUBSET_AND_EMBED');
    setEditTargetPdfStandard(item.targetPdfStandard || 'PDF_A_2B');
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: FontFlatRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await fontFlatApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        fontStrategy: editFontStrategy,
        targetPdfStandard: editTargetPdfStandard,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated font flattener policy "${item.policyName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update font flattener policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: FontFlatRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await fontFlatApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted font flattener policy "${item.policyName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch14ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete font flattener policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r68-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r68-heading" className="text-lg font-semibold text-slate-900">
            R43-F68 — Font Subset, Embed &amp; Outline Flattener
          </h2>
          <p className="font-mono text-xs text-slate-500">{R68_ENDPOINT}</p>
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
        aria-label="Create font flattener policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r68-policy-name" className="block text-xs font-semibold text-slate-700">
            Policy Name
          </label>
          <input
            id="r68-policy-name"
            type="text"
            required
            value={policyName}
            onChange={(e) => setPolicyName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r68-font-strategy" className="block text-xs font-semibold text-slate-700">
            Font Strategy
          </label>
          <select
            id="r68-font-strategy"
            value={fontStrategy}
            onChange={(e) => setFontStrategy(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {FONT_STRATEGY_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r68-pdf-standard" className="block text-xs font-semibold text-slate-700">
            Target PDF Standard
          </label>
          <select
            id="r68-pdf-standard"
            value={targetPdfStandard}
            onChange={(e) => setTargetPdfStandard(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {PDF_STANDARD_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r68-min-glyphs" className="block text-xs font-semibold text-slate-700">
            Subset Min Glyphs
          </label>
          <input
            id="r68-min-glyphs"
            type="number"
            min={1}
            max={5000}
            value={subsetMinGlyphs}
            onChange={(e) => setSubsetMinGlyphs(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r68-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r68-status"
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
              checked={embedBase14Fonts}
              onChange={(e) => setEmbedBase14Fonts(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed Base-14 Fonts
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={convertToOutlines}
              onChange={(e) => setConvertToOutlines(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Convert Glyphs to Outlines
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Font Policy'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Policy Name</th>
              <th className="px-4 py-3">Font Strategy</th>
              <th className="px-4 py-3">Standard</th>
              <th className="px-4 py-3">Glyphs / Flags</th>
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
                    ? 'Loading font flattener policies...'
                    : 'No font flattener policies found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.policyName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit font strategy for ${item.policyName}`}
                          value={editFontStrategy}
                          onChange={(e) => setEditFontStrategy(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {FONT_STRATEGY_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.fontStrategy
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit PDF standard for ${item.policyName}`}
                          value={editTargetPdfStandard}
                          onChange={(e) => setEditTargetPdfStandard(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {PDF_STANDARD_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.targetPdfStandard
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      ≥{item.subsetMinGlyphs} · {item.embedBase14Fonts ? 'Base14' : 'NoBase14'} ·{' '}
                      {item.convertToOutlines ? 'Outlines' : 'KeepText'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.policyName}`}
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
