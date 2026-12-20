import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch10AuthConfig,
  Batch10UiState,
  DeepCompressionRecord,
  R50_ENDPOINT,
  deepCompressionApi,
  getUiStateBadgeClasses,
  isBatch10ApiError,
} from './batch10Api';

interface R50DeepCompressionPanelProps {
  auth: Batch10AuthConfig;
}

const CODEC_OPTIONS = ['JBIG2_JPEG2K_HYBRID', 'JBIG2_LOSSLESS', 'JPEG2000_WAVELET', 'CCITT_G4'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R50DeepCompressionPanel({ auth }: R50DeepCompressionPanelProps) {
  const [items, setItems] = useState<DeepCompressionRecord[]>([]);
  const [uiState, setUiState] = useState<Batch10UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [presetName, setPresetName] = useState<string>('archival-mrc-300dpi');
  const [compressionCodec, setCompressionCodec] = useState<string>('JBIG2_JPEG2K_HYBRID');
  const [targetDpi, setTargetDpi] = useState<string>('300');
  const [mrcLayerSplit, setMrcLayerSplit] = useState<boolean>(true);
  const [losslessMask, setLosslessMask] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editCompressionCodec, setEditCompressionCodec] = useState<string>('JBIG2_JPEG2K_HYBRID');
  const [editTargetDpi, setEditTargetDpi] = useState<string>('300');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await deepCompressionApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Deep compression service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load deep compression presets.',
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
    const parsedDpi = Number.parseInt(targetDpi, 10);

    if (!presetName.trim()) {
      setErrorMessage('Preset name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('Target DPI must be an integer between 72 and 1200.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await deepCompressionApi.create(auth, {
        presetName: presetName.trim(),
        compressionCodec,
        targetDpi: parsedDpi,
        mrcLayerSplit,
        losslessMask,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created deep compression preset "${presetName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create deep compression preset.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: DeepCompressionRecord) => {
    setEditingId(item.id);
    setEditCompressionCodec(item.compressionCodec || 'JBIG2_JPEG2K_HYBRID');
    setEditTargetDpi(String(item.targetDpi ?? 300));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: DeepCompressionRecord) => {
    const parsedDpi = Number.parseInt(editTargetDpi, 10);
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('Target DPI must be an integer between 72 and 1200.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await deepCompressionApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        compressionCodec: editCompressionCodec,
        targetDpi: parsedDpi,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated deep compression preset "${item.presetName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update deep compression preset.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: DeepCompressionRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await deepCompressionApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted deep compression preset "${item.presetName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete deep compression preset.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r50-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r50-heading" className="text-lg font-semibold text-slate-900">
            R43-F50 — Deep Compression MRC + JBIG2/JPEG2K
          </h2>
          <p className="font-mono text-xs text-slate-500">{R50_ENDPOINT}</p>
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
        aria-label="Create deep compression preset"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r50-preset-name" className="block text-xs font-semibold text-slate-700">
            Preset Name
          </label>
          <input
            id="r50-preset-name"
            type="text"
            required
            value={presetName}
            onChange={(e) => setPresetName(e.target.value)}
            placeholder="archival-mrc-300dpi"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r50-codec" className="block text-xs font-semibold text-slate-700">
            Compression Codec
          </label>
          <select
            id="r50-codec"
            value={compressionCodec}
            onChange={(e) => setCompressionCodec(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {CODEC_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r50-target-dpi" className="block text-xs font-semibold text-slate-700">
            Target DPI (72–1200)
          </label>
          <input
            id="r50-target-dpi"
            type="number"
            min={72}
            max={1200}
            required
            value={targetDpi}
            onChange={(e) => setTargetDpi(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r50-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r50-status"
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
          <label htmlFor="r50-mrc-split" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r50-mrc-split"
              type="checkbox"
              checked={mrcLayerSplit}
              onChange={(e) => setMrcLayerSplit(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            MRC 3-Layer Split
          </label>
          <label htmlFor="r50-lossless-mask" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r50-lossless-mask"
              type="checkbox"
              checked={losslessMask}
              onChange={(e) => setLosslessMask(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Lossless Text Mask
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Compression Preset'}
          </button>
        </div>
      </form>

      <div aria-label="Deep compression presets list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading deep compression presets...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No deep compression presets configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Preset Name</th>
                  <th scope="col" className="px-4 py-3">Codec</th>
                  <th scope="col" className="px-4 py-3">Target DPI</th>
                  <th scope="col" className="px-4 py-3">Options</th>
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
                            <label htmlFor={`r50-edit-codec-${item.id}`} className="sr-only">
                              Compression codec
                            </label>
                            <select
                              id={`r50-edit-codec-${item.id}`}
                              value={editCompressionCodec}
                              onChange={(e) => setEditCompressionCodec(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {CODEC_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.compressionCodec}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r50-edit-dpi-${item.id}`} className="sr-only">
                              Target DPI
                            </label>
                            <input
                              id={`r50-edit-dpi-${item.id}`}
                              type="number"
                              min={72}
                              max={1200}
                              value={editTargetDpi}
                              onChange={(e) => setEditTargetDpi(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.targetDpi} dpi
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.mrcLayerSplit ? 'MRC split' : 'Single layer'}
                        {' · '}
                        {item.losslessMask ? 'Lossless mask' : 'Lossy mask'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r50-edit-status-${item.id}`} className="sr-only">
                              Preset status
                            </label>
                            <select
                              id={`r50-edit-status-${item.id}`}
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
