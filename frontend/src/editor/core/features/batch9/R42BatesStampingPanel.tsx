import React, { useCallback, useEffect, useState } from 'react';
import {
  BatesStampingRecord,
  Batch9AuthConfig,
  Batch9UiState,
  R42_ENDPOINT,
  batesStampingApi,
  getUiStateBadgeClasses,
  isBatch9ApiError,
} from './batch9Api';

interface R42BatesStampingPanelProps {
  auth: Batch9AuthConfig;
}

const POSITION_OPTIONS = ['BOTTOM_RIGHT', 'BOTTOM_LEFT', 'BOTTOM_CENTER', 'TOP_RIGHT', 'TOP_LEFT'];
const STATUS_OPTIONS = ['PENDING', 'STAMPING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R42BatesStampingPanel({ auth }: R42BatesStampingPanelProps) {
  const [items, setItems] = useState<BatesStampingRecord[]>([]);
  const [uiState, setUiState] = useState<Batch9UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [matterId, setMatterId] = useState<string>('MATTER-2026-042');
  const [prefix, setPrefix] = useState<string>('EXH');
  const [startNumber, setStartNumber] = useState<string>('1');
  const [zeroPadWidth, setZeroPadWidth] = useState<string>('6');
  const [position, setPosition] = useState<string>('BOTTOM_RIGHT');
  const [includeSlipSheet, setIncludeSlipSheet] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editPrefix, setEditPrefix] = useState<string>('EXH');
  const [editPosition, setEditPosition] = useState<string>('BOTTOM_RIGHT');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await batesStampingApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Bates stamping service responded in degraded mode; showing latest profiles.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch9ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load Bates stamping profiles.',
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
    const parsedStart = Number.parseInt(startNumber, 10);
    const parsedPad = Number.parseInt(zeroPadWidth, 10);

    if (!matterId.trim() || !prefix.trim()) {
      setErrorMessage('Matter ID and Bates prefix are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedStart) || parsedStart < 0) {
      setErrorMessage('Start number must be a non-negative integer.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedPad) || parsedPad < 1 || parsedPad > 12) {
      setErrorMessage('Zero-pad width must be an integer between 1 and 12.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batesStampingApi.create(auth, {
        matterId: matterId.trim(),
        prefix: prefix.trim(),
        startNumber: parsedStart,
        zeroPadWidth: parsedPad,
        includeSlipSheet,
        position,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created Bates stamping profile for matter "${matterId.trim()}" (${prefix.trim()}).`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create Bates stamping profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: BatesStampingRecord) => {
    setEditingId(item.id);
    setEditPrefix(item.prefix || 'EXH');
    setEditPosition(item.position || 'BOTTOM_RIGHT');
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: BatesStampingRecord) => {
    if (!editPrefix.trim()) {
      setErrorMessage('Bates prefix cannot be empty.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batesStampingApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        prefix: editPrefix.trim(),
        position: editPosition,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated Bates profile "${item.matterId}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update Bates stamping profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: BatesStampingRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batesStampingApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted Bates stamping profile "${item.matterId}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete Bates stamping profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r42-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r42-heading" className="text-lg font-semibold text-slate-900">
            R43-F42 — Legal Bates Stamping &amp; Slip-Sheets
          </h2>
          <p className="font-mono text-xs text-slate-500">{R42_ENDPOINT}</p>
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
        aria-label="Create Bates stamping profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r42-matter-id" className="block text-xs font-semibold text-slate-700">
            Matter ID
          </label>
          <input
            id="r42-matter-id"
            type="text"
            required
            value={matterId}
            onChange={(e) => setMatterId(e.target.value)}
            placeholder="MATTER-2026-042"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r42-prefix" className="block text-xs font-semibold text-slate-700">
            Bates Prefix
          </label>
          <input
            id="r42-prefix"
            type="text"
            required
            value={prefix}
            onChange={(e) => setPrefix(e.target.value)}
            placeholder="EXH"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r42-start-number" className="block text-xs font-semibold text-slate-700">
            Start Number
          </label>
          <input
            id="r42-start-number"
            type="number"
            min={0}
            required
            value={startNumber}
            onChange={(e) => setStartNumber(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r42-zero-pad" className="block text-xs font-semibold text-slate-700">
            Zero-Pad Width (1–12)
          </label>
          <input
            id="r42-zero-pad"
            type="number"
            min={1}
            max={12}
            required
            value={zeroPadWidth}
            onChange={(e) => setZeroPadWidth(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r42-position" className="block text-xs font-semibold text-slate-700">
            Stamp Position
          </label>
          <select
            id="r42-position"
            value={position}
            onChange={(e) => setPosition(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {POSITION_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r42-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r42-status"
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

        <div className="flex items-center">
          <label htmlFor="r42-slip-sheet" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r42-slip-sheet"
              type="checkbox"
              checked={includeSlipSheet}
              onChange={(e) => setIncludeSlipSheet(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Generate Exhibit Slip-Sheets
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Bates Profile'}
          </button>
        </div>
      </form>

      <div aria-label="Bates stamping profiles list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading Bates stamping profiles...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No Bates stamping profiles configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Matter ID</th>
                  <th scope="col" className="px-4 py-3">Prefix</th>
                  <th scope="col" className="px-4 py-3">Sequence</th>
                  <th scope="col" className="px-4 py-3">Position</th>
                  <th scope="col" className="px-4 py-3">Status &amp; Ver</th>
                  <th scope="col" className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-200 bg-white">
                {items.map((item) => {
                  const isEditing = editingId === item.id;
                  const isBusy = busyId === item.id;
                  const paddedSample = `${item.prefix}-${String(item.startNumber ?? 1).padStart(item.zeroPadWidth ?? 6, '0')}`;
                  return (
                    <tr key={item.id} className="hover:bg-slate-50">
                      <td className="px-4 py-3 font-medium text-slate-900">
                        <div>{item.matterId}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r42-edit-prefix-${item.id}`} className="sr-only">
                              Bates prefix
                            </label>
                            <input
                              id={`r42-edit-prefix-${item.id}`}
                              type="text"
                              value={editPrefix}
                              onChange={(e) => setEditPrefix(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.prefix}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        <span className="font-mono">{paddedSample}</span>
                        {item.includeSlipSheet ? ' · Slip-sheet' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r42-edit-pos-${item.id}`} className="sr-only">
                              Stamp position
                            </label>
                            <select
                              id={`r42-edit-pos-${item.id}`}
                              value={editPosition}
                              onChange={(e) => setEditPosition(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {POSITION_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.position}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r42-edit-status-${item.id}`} className="sr-only">
                              Bates profile status
                            </label>
                            <select
                              id={`r42-edit-status-${item.id}`}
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
