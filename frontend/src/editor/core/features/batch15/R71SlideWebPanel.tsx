import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch15AuthConfig,
  Batch15UiState,
  Batch15UsageMetrics,
  R71_ENDPOINT,
  SlideWebRecord,
  getUiStateBadgeClasses,
  isBatch15ApiError,
  slideWebApi,
} from './batch15Api';

interface R71SlideWebPanelProps {
  auth: Batch15AuthConfig;
}

const SOURCE_ASSET_OPTIONS = [
  'SLIDE_DECK_PPTX',
  'WEB_PAGE_HTML',
  'FIGMA_FRAME_SVG',
  'MARKDOWN_SLIDES',
];
const PAGE_LAYOUT_OPTIONS = [
  'WIDESCREEN_16_9',
  'A4_PORTRAIT',
  'US_LETTER_LANDSCAPE',
  'CONTINUOUS_SCROLL',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R71SlideWebPanel({ auth }: R71SlideWebPanelProps) {
  const [items, setItems] = useState<SlideWebRecord[]>([]);
  const [usage, setUsage] = useState<Batch15UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch15UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [importerName, setImporterName] = useState<string>('marketing-deck-importer');
  const [sourceAssetType, setSourceAssetType] = useState<string>('SLIDE_DECK_PPTX');
  const [pageLayoutMode, setPageLayoutMode] = useState<string>('WIDESCREEN_16_9');
  const [maxRenderDpi, setMaxRenderDpi] = useState<string>('300');
  const [embedWebFonts, setEmbedWebFonts] = useState<boolean>(true);
  const [stripTrackerScripts, setStripTrackerScripts] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editPageLayoutMode, setEditPageLayoutMode] = useState<string>('WIDESCREEN_16_9');
  const [editMaxRenderDpi, setEditMaxRenderDpi] = useState<string>('300');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await slideWebApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Slide & web importer responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load slide & web importer profiles.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await slideWebApi.getUsage(auth);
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
    const parsedDpi = Number.parseInt(maxRenderDpi, 10);

    if (!importerName.trim()) {
      setErrorMessage('Importer name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('Max render DPI must be between 72 and 1200.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await slideWebApi.create(auth, {
        importerName: importerName.trim(),
        sourceAssetType,
        pageLayoutMode,
        maxRenderDpi: parsedDpi,
        embedWebFonts,
        stripTrackerScripts,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created slide & web importer "${importerName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create slide & web importer.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: SlideWebRecord) => {
    setEditingId(item.id);
    setEditPageLayoutMode(item.pageLayoutMode || 'WIDESCREEN_16_9');
    setEditMaxRenderDpi(String(item.maxRenderDpi ?? 300));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: SlideWebRecord) => {
    const parsedDpi = Number.parseInt(editMaxRenderDpi, 10);
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('Max render DPI must be between 72 and 1200.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await slideWebApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        pageLayoutMode: editPageLayoutMode,
        maxRenderDpi: parsedDpi,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated importer "${item.importerName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update slide & web importer.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: SlideWebRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await slideWebApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted importer "${item.importerName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete slide & web importer.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r71-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r71-heading" className="text-lg font-semibold text-slate-900">
            R43-F71 — R30/R05 Slide &amp; Web-Asset PDF Importer
          </h2>
          <p className="font-mono text-xs text-slate-500">{R71_ENDPOINT}</p>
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
        aria-label="Create slide and web asset importer"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r71-importer-name" className="block text-xs font-semibold text-slate-700">
            Importer Name
          </label>
          <input
            id="r71-importer-name"
            type="text"
            required
            value={importerName}
            onChange={(e) => setImporterName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r71-source-asset" className="block text-xs font-semibold text-slate-700">
            Source Asset Type
          </label>
          <select
            id="r71-source-asset"
            value={sourceAssetType}
            onChange={(e) => setSourceAssetType(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SOURCE_ASSET_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r71-page-layout" className="block text-xs font-semibold text-slate-700">
            Page Layout Mode
          </label>
          <select
            id="r71-page-layout"
            value={pageLayoutMode}
            onChange={(e) => setPageLayoutMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {PAGE_LAYOUT_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r71-render-dpi" className="block text-xs font-semibold text-slate-700">
            Max Render DPI
          </label>
          <input
            id="r71-render-dpi"
            type="number"
            min={72}
            max={1200}
            step={1}
            value={maxRenderDpi}
            onChange={(e) => setMaxRenderDpi(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r71-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r71-status"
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
              checked={embedWebFonts}
              onChange={(e) => setEmbedWebFonts(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed Web Fonts
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={stripTrackerScripts}
              onChange={(e) => setStripTrackerScripts(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strip Tracker Scripts
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Importer Profile'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Importer</th>
              <th className="px-4 py-3">Source Asset</th>
              <th className="px-4 py-3">Layout</th>
              <th className="px-4 py-3">DPI</th>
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
                    ? 'Loading slide & web importer profiles...'
                    : 'No slide & web importer profiles found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.importerName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.sourceAssetType}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit page layout for ${item.importerName}`}
                          value={editPageLayoutMode}
                          onChange={(e) => setEditPageLayoutMode(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {PAGE_LAYOUT_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.pageLayoutMode
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit max render DPI for ${item.importerName}`}
                          type="number"
                          min={72}
                          max={1200}
                          value={editMaxRenderDpi}
                          onChange={(e) => setEditMaxRenderDpi(e.target.value)}
                          className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.maxRenderDpi} dpi`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.embedWebFonts ? 'EmbedFonts' : 'SystemFonts'} ·{' '}
                      {item.stripTrackerScripts ? 'NoTrackers' : 'KeepScripts'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.importerName}`}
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
