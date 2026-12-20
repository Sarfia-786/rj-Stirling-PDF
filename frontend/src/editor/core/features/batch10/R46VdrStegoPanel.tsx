import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch10AuthConfig,
  Batch10UiState,
  R46_ENDPOINT,
  VdrStegoRecord,
  getUiStateBadgeClasses,
  isBatch10ApiError,
  vdrStegoApi,
} from './batch10Api';

interface R46VdrStegoPanelProps {
  auth: Batch10AuthConfig;
}

const STEGO_MODE_OPTIONS = ['LSB_SPECTRAL', 'ZERO_WIDTH_UNICODE', 'GLYPH_PERTURBATION', 'VISIBLE_ONLY'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R46VdrStegoPanel({ auth }: R46VdrStegoPanelProps) {
  const [items, setItems] = useState<VdrStegoRecord[]>([]);
  const [uiState, setUiState] = useState<Batch10UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [roomId, setRoomId] = useState<string>('vdr-deal-room-001');
  const [watermarkTemplate, setWatermarkTemplate] = useState<string>('{{viewer_email}} | {{timestamp}}');
  const [stegoMode, setStegoMode] = useState<string>('LSB_SPECTRAL');
  const [opacityPercent, setOpacityPercent] = useState<string>('25');
  const [forensicHashEnabled, setForensicHashEnabled] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStegoMode, setEditStegoMode] = useState<string>('LSB_SPECTRAL');
  const [editOpacityPercent, setEditOpacityPercent] = useState<string>('25');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await vdrStegoApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'VDR watermark & stego service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load VDR watermark & stego policies.',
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
    const parsedOpacity = Number.parseInt(opacityPercent, 10);

    if (!roomId.trim()) {
      setErrorMessage('Room ID is required.');
      setUiState('error');
      return;
    }
    if (!watermarkTemplate.trim()) {
      setErrorMessage('Watermark template is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedOpacity) || parsedOpacity < 5 || parsedOpacity > 100) {
      setErrorMessage('Opacity must be an integer between 5 and 100.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await vdrStegoApi.create(auth, {
        roomId: roomId.trim(),
        watermarkTemplate: watermarkTemplate.trim(),
        stegoMode,
        opacityPercent: parsedOpacity,
        forensicHashEnabled,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created VDR watermark & stego policy for room "${roomId.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create VDR watermark & stego policy.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: VdrStegoRecord) => {
    setEditingId(item.id);
    setEditStegoMode(item.stegoMode || 'LSB_SPECTRAL');
    setEditOpacityPercent(String(item.opacityPercent ?? 25));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: VdrStegoRecord) => {
    const parsedOpacity = Number.parseInt(editOpacityPercent, 10);
    if (!Number.isFinite(parsedOpacity) || parsedOpacity < 5 || parsedOpacity > 100) {
      setErrorMessage('Opacity must be an integer between 5 and 100.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await vdrStegoApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        stegoMode: editStegoMode,
        opacityPercent: parsedOpacity,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated VDR stego policy "${item.roomId}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update VDR stego policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: VdrStegoRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await vdrStegoApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted VDR stego policy "${item.roomId}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete VDR stego policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r46-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r46-heading" className="text-lg font-semibold text-slate-900">
            R43-F46 — R35 Dynamic VDR Watermark &amp; Stego
          </h2>
          <p className="font-mono text-xs text-slate-500">{R46_ENDPOINT}</p>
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
        aria-label="Create VDR watermark and stego policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r46-room-id" className="block text-xs font-semibold text-slate-700">
            Room ID
          </label>
          <input
            id="r46-room-id"
            type="text"
            required
            value={roomId}
            onChange={(e) => setRoomId(e.target.value)}
            placeholder="vdr-deal-room-001"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r46-template" className="block text-xs font-semibold text-slate-700">
            Watermark Template
          </label>
          <input
            id="r46-template"
            type="text"
            required
            value={watermarkTemplate}
            onChange={(e) => setWatermarkTemplate(e.target.value)}
            placeholder="{{viewer_email}} | {{timestamp}}"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r46-stego-mode" className="block text-xs font-semibold text-slate-700">
            Stego Mode
          </label>
          <select
            id="r46-stego-mode"
            value={stegoMode}
            onChange={(e) => setStegoMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {STEGO_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r46-opacity" className="block text-xs font-semibold text-slate-700">
            Opacity % (5–100)
          </label>
          <input
            id="r46-opacity"
            type="number"
            min={5}
            max={100}
            required
            value={opacityPercent}
            onChange={(e) => setOpacityPercent(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r46-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r46-status"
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
          <label htmlFor="r46-forensic-hash" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r46-forensic-hash"
              type="checkbox"
              checked={forensicHashEnabled}
              onChange={(e) => setForensicHashEnabled(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed Forensic Digest
          </label>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create VDR Policy'}
          </button>
        </div>
      </form>

      <div aria-label="VDR watermark and stego policies list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading VDR watermark &amp; stego policies...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No VDR watermark &amp; stego policies configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Room ID</th>
                  <th scope="col" className="px-4 py-3">Template</th>
                  <th scope="col" className="px-4 py-3">Stego Mode</th>
                  <th scope="col" className="px-4 py-3">Opacity</th>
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
                        <div>{item.roomId}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        <span className="font-mono">{item.watermarkTemplate}</span>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r46-edit-mode-${item.id}`} className="sr-only">
                              Stego mode
                            </label>
                            <select
                              id={`r46-edit-mode-${item.id}`}
                              value={editStegoMode}
                              onChange={(e) => setEditStegoMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {STEGO_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.stegoMode}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r46-edit-opacity-${item.id}`} className="sr-only">
                              Opacity percent
                            </label>
                            <input
                              id={`r46-edit-opacity-${item.id}`}
                              type="number"
                              min={5}
                              max={100}
                              value={editOpacityPercent}
                              onChange={(e) => setEditOpacityPercent(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.opacityPercent}%{item.forensicHashEnabled ? ' · digest' : ''}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r46-edit-status-${item.id}`} className="sr-only">
                              Policy status
                            </label>
                            <select
                              id={`r46-edit-status-${item.id}`}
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
