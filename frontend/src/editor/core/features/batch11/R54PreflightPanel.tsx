import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch11AuthConfig,
  Batch11UiState,
  PreflightRecord,
  R54_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch11ApiError,
  preflightApi,
} from './batch11Api';

interface R54PreflightPanelProps {
  auth: Batch11AuthConfig;
}

const LAYOUT_OPTIONS = ['BOOKLET_SADDLE', 'N_UP_2X1', 'N_UP_2X2', 'SINGLE_TRIM'];
const COLOR_SPACE_OPTIONS = ['CMYK_FOGRA39', 'CMYK_SWOP', 'GRAYSCALE', 'SRGB'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R54PreflightPanel({ auth }: R54PreflightPanelProps) {
  const [items, setItems] = useState<PreflightRecord[]>([]);
  const [uiState, setUiState] = useState<Batch11UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [presetName, setPresetName] = useState<string>('commercial-booklet-cmyk');
  const [impositionLayout, setImpositionLayout] = useState<string>('BOOKLET_SADDLE');
  const [targetColorSpace, setTargetColorSpace] = useState<string>('CMYK_FOGRA39');
  const [bleedMm, setBleedMm] = useState<string>('3');
  const [autoCropMarks, setAutoCropMarks] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editLayout, setEditLayout] = useState<string>('BOOKLET_SADDLE');
  const [editBleedMm, setEditBleedMm] = useState<string>('3');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await preflightApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Print preflight service responded in degraded mode; showing latest presets.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch11ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load print preflight presets.',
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
    const parsedBleed = Number.parseFloat(bleedMm);

    if (!presetName.trim()) {
      setErrorMessage('Preset name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedBleed) || parsedBleed < 0 || parsedBleed > 25) {
      setErrorMessage('Bleed must be between 0 and 25 mm.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await preflightApi.create(auth, {
        presetName: presetName.trim(),
        impositionLayout,
        targetColorSpace,
        bleedMm: parsedBleed,
        autoCropMarks,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created print preflight preset "${presetName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create print preflight preset.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: PreflightRecord) => {
    setEditingId(item.id);
    setEditLayout(item.impositionLayout || 'BOOKLET_SADDLE');
    setEditBleedMm(String(item.bleedMm ?? 3));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: PreflightRecord) => {
    const parsedBleed = Number.parseFloat(editBleedMm);
    if (!Number.isFinite(parsedBleed) || parsedBleed < 0 || parsedBleed > 25) {
      setErrorMessage('Bleed must be between 0 and 25 mm.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await preflightApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        impositionLayout: editLayout,
        bleedMm: parsedBleed,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated print preflight preset "${item.presetName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update print preflight preset.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: PreflightRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await preflightApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted print preflight preset "${item.presetName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete print preflight preset.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r54-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r54-heading" className="text-lg font-semibold text-slate-900">
            R43-F54 — Booklet, N-Up, Crop &amp; Print Preflight
          </h2>
          <p className="font-mono text-xs text-slate-500">{R54_ENDPOINT}</p>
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
        aria-label="Create print preflight preset"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r54-preset-name" className="block text-xs font-semibold text-slate-700">
            Preset Name
          </label>
          <input
            id="r54-preset-name"
            type="text"
            required
            value={presetName}
            onChange={(e) => setPresetName(e.target.value)}
            placeholder="commercial-booklet-cmyk"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r54-layout" className="block text-xs font-semibold text-slate-700">
            Imposition Layout
          </label>
          <select
            id="r54-layout"
            value={impositionLayout}
            onChange={(e) => setImpositionLayout(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {LAYOUT_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r54-colorspace" className="block text-xs font-semibold text-slate-700">
            Target Color Space
          </label>
          <select
            id="r54-colorspace"
            value={targetColorSpace}
            onChange={(e) => setTargetColorSpace(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {COLOR_SPACE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r54-bleed" className="block text-xs font-semibold text-slate-700">
            Bleed (mm, 0–25)
          </label>
          <input
            id="r54-bleed"
            type="number"
            step="0.5"
            min={0}
            max={25}
            required
            value={bleedMm}
            onChange={(e) => setBleedMm(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r54-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r54-status"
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

        <div className="flex flex-wrap items-end justify-between gap-4">
          <label htmlFor="r54-crop-marks" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r54-crop-marks"
              type="checkbox"
              checked={autoCropMarks}
              onChange={(e) => setAutoCropMarks(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Auto Crop Marks
          </label>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Preflight Preset'}
          </button>
        </div>
      </form>

      <div aria-label="Print preflight presets list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading print preflight presets...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No print preflight presets configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Preset Name</th>
                  <th scope="col" className="px-4 py-3">Layout</th>
                  <th scope="col" className="px-4 py-3">Color Space</th>
                  <th scope="col" className="px-4 py-3">Bleed</th>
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
                        <div>{item.presetName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r54-edit-layout-${item.id}`} className="sr-only">
                              Imposition layout
                            </label>
                            <select
                              id={`r54-edit-layout-${item.id}`}
                              value={editLayout}
                              onChange={(e) => setEditLayout(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {LAYOUT_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.impositionLayout}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.targetColorSpace}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r54-edit-bleed-${item.id}`} className="sr-only">
                              Bleed millimeters
                            </label>
                            <input
                              id={`r54-edit-bleed-${item.id}`}
                              type="number"
                              step="0.5"
                              min={0}
                              max={25}
                              value={editBleedMm}
                              onChange={(e) => setEditBleedMm(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.bleedMm}mm{item.autoCropMarks ? ' · crop' : ''}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r54-edit-status-${item.id}`} className="sr-only">
                              Preset status
                            </label>
                            <select
                              id={`r54-edit-status-${item.id}`}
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
