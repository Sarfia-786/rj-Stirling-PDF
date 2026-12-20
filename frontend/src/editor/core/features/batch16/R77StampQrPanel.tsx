import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch16AuthConfig,
  Batch16UiState,
  Batch16UsageMetrics,
  R77_ENDPOINT,
  StampQrRecord,
  getUiStateBadgeClasses,
  isBatch16ApiError,
  stampQrApi,
} from './batch16Api';

interface R77StampQrPanelProps {
  auth: Batch16AuthConfig;
}

const ASSET_CATEGORY_OPTIONS = [
  'CORPORATE_SEAL',
  'DYNAMIC_QR_CODE',
  'APPROVAL_STAMP',
  'DATE_COUNTER_STAMP',
  'WATERMARK_BADGE',
];
const QR_ERROR_CORRECTION_OPTIONS = ['L_7_PCT', 'M_15_PCT', 'Q_25_PCT', 'H_30_PCT'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R77StampQrPanel({ auth }: R77StampQrPanelProps) {
  const [items, setItems] = useState<StampQrRecord[]>([]);
  const [usage, setUsage] = useState<Batch16UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch16UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [assetName, setAssetName] = useState<string>('approved-seal-v2');
  const [assetCategory, setAssetCategory] = useState<string>('CORPORATE_SEAL');
  const [qrErrorCorrection, setQrErrorCorrection] = useState<string>('Q_25_PCT');
  const [dpiResolution, setDpiResolution] = useState<string>('300');
  const [embedVectorSvg, setEmbedVectorSvg] = useState<boolean>(true);
  const [requireApprovalLock, setRequireApprovalLock] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editQrErrorCorrection, setEditQrErrorCorrection] = useState<string>('Q_25_PCT');
  const [editDpiResolution, setEditDpiResolution] = useState<string>('300');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await stampQrApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Stamp, QR & seal library responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch16ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load stamp, QR & seal assets.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await stampQrApi.getUsage(auth);
      setUsage(res.data);
      setCorrelationId(res.correlationId);
    } catch (err) {
      if (isBatch16ApiError(err)) {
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
    const parsedDpi = Number.parseInt(dpiResolution, 10);

    if (!assetName.trim()) {
      setErrorMessage('Asset name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('DPI resolution must be between 72 and 1200.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await stampQrApi.create(auth, {
        assetName: assetName.trim(),
        assetCategory,
        qrErrorCorrection,
        dpiResolution: parsedDpi,
        embedVectorSvg,
        requireApprovalLock,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created stamp/QR asset "${assetName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create stamp/QR asset.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: StampQrRecord) => {
    setEditingId(item.id);
    setEditQrErrorCorrection(item.qrErrorCorrection || 'Q_25_PCT');
    setEditDpiResolution(String(item.dpiResolution ?? 300));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: StampQrRecord) => {
    const parsedDpi = Number.parseInt(editDpiResolution, 10);
    if (!Number.isFinite(parsedDpi) || parsedDpi < 72 || parsedDpi > 1200) {
      setErrorMessage('DPI resolution must be between 72 and 1200.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await stampQrApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        qrErrorCorrection: editQrErrorCorrection,
        dpiResolution: parsedDpi,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated stamp/QR asset "${item.assetName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update stamp/QR asset.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: StampQrRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await stampQrApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted stamp/QR asset "${item.assetName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch16ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete stamp/QR asset.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r77-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r77-heading" className="text-lg font-semibold text-slate-900">
            R43-F77 — Custom Stamp, QR &amp; Seal Library
          </h2>
          <p className="font-mono text-xs text-slate-500">{R77_ENDPOINT}</p>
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
        aria-label="Create custom stamp, QR, or seal asset"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r77-asset-name" className="block text-xs font-semibold text-slate-700">
            Asset Name
          </label>
          <input
            id="r77-asset-name"
            type="text"
            required
            value={assetName}
            onChange={(e) => setAssetName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r77-asset-category" className="block text-xs font-semibold text-slate-700">
            Asset Category
          </label>
          <select
            id="r77-asset-category"
            value={assetCategory}
            onChange={(e) => setAssetCategory(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {ASSET_CATEGORY_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r77-qr-ecc" className="block text-xs font-semibold text-slate-700">
            QR Error Correction
          </label>
          <select
            id="r77-qr-ecc"
            value={qrErrorCorrection}
            onChange={(e) => setQrErrorCorrection(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {QR_ERROR_CORRECTION_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r77-dpi-res" className="block text-xs font-semibold text-slate-700">
            DPI Resolution
          </label>
          <input
            id="r77-dpi-res"
            type="number"
            min={72}
            max={1200}
            step={1}
            value={dpiResolution}
            onChange={(e) => setDpiResolution(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r77-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r77-status"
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
              checked={embedVectorSvg}
              onChange={(e) => setEmbedVectorSvg(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed Vector SVG
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={requireApprovalLock}
              onChange={(e) => setRequireApprovalLock(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Require Approval Lock
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Stamp/QR Asset'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Asset</th>
              <th className="px-4 py-3">Category</th>
              <th className="px-4 py-3">QR ECC</th>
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
                    ? 'Loading stamp, QR & seal assets...'
                    : 'No stamp, QR & seal assets found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.assetName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.assetCategory}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit QR error correction for ${item.assetName}`}
                          value={editQrErrorCorrection}
                          onChange={(e) => setEditQrErrorCorrection(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {QR_ERROR_CORRECTION_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.qrErrorCorrection
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit DPI resolution for ${item.assetName}`}
                          type="number"
                          min={72}
                          max={1200}
                          value={editDpiResolution}
                          onChange={(e) => setEditDpiResolution(e.target.value)}
                          className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.dpiResolution} dpi`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.embedVectorSvg ? 'VectorSVG' : 'Raster'} ·{' '}
                      {item.requireApprovalLock ? 'Locked' : 'Unlocked'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.assetName}`}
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
