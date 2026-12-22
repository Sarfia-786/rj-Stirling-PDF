import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch7AuthConfig,
  Batch7UiState,
  R33_ENDPOINT,
  batch7Fetch,
  extractCollection,
  generateIdempotencyKey,
  getUiStateBadgeClasses,
  isBatch7ApiError,
} from './batch7Api';

export interface I18nComplianceRecord {
  id: string;
  locale: string;
  complianceRegime: string;
  residencyRegion: string;
  retentionDays: number;
  status: string;
  version: number;
  rtl?: boolean;
  createdAt?: string;
  updatedAt?: string;
}

interface R33I18nCompliancePanelProps {
  auth: Batch7AuthConfig;
}

const REGIME_OPTIONS = ['GDPR', 'DPDP_INDIA', 'CCPA', 'HIPAA', 'PDPA_SG', 'LGPD'];
const STATUS_OPTIONS = ['ACTIVE', 'AUDIT_REQUIRED', 'DEGRADED', 'SUSPENDED', 'ARCHIVED'];

export default function R33I18nCompliancePanel({ auth }: R33I18nCompliancePanelProps) {
  const [items, setItems] = useState<I18nComplianceRecord[]>([]);
  const [uiState, setUiState] = useState<Batch7UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [locale, setLocale] = useState<string>('ar-AE');
  const [complianceRegime, setComplianceRegime] = useState<string>('GDPR');
  const [residencyRegion, setResidencyRegion] = useState<string>('eu-central-1');
  const [retentionDays, setRetentionDays] = useState<string>('365');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');
  const [editRetentionDays, setEditRetentionDays] = useState<string>('365');

  const loadPacks = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await batch7Fetch<unknown>(R33_ENDPOINT, auth, { method: 'GET' });
        const list = extractCollection<I18nComplianceRecord>(res.data);
        setItems(list);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Compliance pack service is in degraded mode; showing cached policies.');
        } else if (list.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch7ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(err instanceof Error ? err.message : 'Failed to load i18n compliance packs.');
          setUiState('error');
        }
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadPacks();
  }, [loadPacks]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const days = Number.parseInt(retentionDays, 10);
    if (!locale.trim() || !complianceRegime.trim() || !residencyRegion.trim()) {
      setErrorMessage('Locale, compliance regime, and residency region are required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(days) || days <= 0) {
      setErrorMessage('Retention days must be a positive integer.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<I18nComplianceRecord>(R33_ENDPOINT, auth, {
        method: 'POST',
        idempotencyKey: generateIdempotencyKey('r33-create'),
        body: {
          locale: locale.trim(),
          complianceRegime: complianceRegime.trim(),
          residencyRegion: residencyRegion.trim(),
          retentionDays: days,
        },
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created compliance pack for locale "${locale.trim()}" (${complianceRegime}).`);
      await loadPacks(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to create compliance pack.');
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: I18nComplianceRecord) => {
    setEditingId(item.id);
    setEditStatus(item.status || 'ACTIVE');
    setEditRetentionDays(String(item.retentionDays ?? 365));
    setErrorMessage('');
  };

  const handleUpdate = async (item: I18nComplianceRecord) => {
    const days = Number.parseInt(editRetentionDays, 10);
    if (!Number.isFinite(days) || days <= 0) {
      setErrorMessage('Retention days must be a positive integer.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<I18nComplianceRecord>(
        `${R33_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'PATCH',
          idempotencyKey: generateIdempotencyKey('r33-patch'),
          body: {
            expectedVersion: item.version ?? 0,
            status: editStatus,
            retentionDays: days,
          },
        },
      );
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(
        `Updated compliance pack "${item.locale}" (${editStatus}, ${days} days retention).`,
      );
      await loadPacks(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to update compliance pack.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: I18nComplianceRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await batch7Fetch<void>(
        `${R33_ENDPOINT}/${encodeURIComponent(item.id)}`,
        auth,
        {
          method: 'DELETE',
          idempotencyKey: generateIdempotencyKey('r33-del'),
        },
      );
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted compliance pack "${item.locale}".`);
      await loadPacks(true);
    } catch (err) {
      if (isBatch7ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(err instanceof Error ? err.message : 'Failed to delete compliance pack.');
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r33-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r33-heading" className="text-lg font-semibold text-slate-900">
            R43-F33 — Full i18n, RTL &amp; Regional Compliance Pack
          </h2>
          <p className="text-xs text-slate-500 font-mono">{R33_ENDPOINT}</p>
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
            onClick={() => void loadPacks()}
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
        aria-label="Create i18n and regional compliance pack"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r33-locale" className="block text-xs font-semibold text-slate-700">
            Locale (e.g. ar-AE, he-IL, de-DE, hi-IN)
          </label>
          <input
            id="r33-locale"
            type="text"
            required
            value={locale}
            onChange={(e) => setLocale(e.target.value)}
            placeholder="ar-AE"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r33-regime" className="block text-xs font-semibold text-slate-700">
            Compliance Regime
          </label>
          <select
            id="r33-regime"
            value={complianceRegime}
            onChange={(e) => setComplianceRegime(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {REGIME_OPTIONS.map((reg) => (
              <option key={reg} value={reg}>
                {reg}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r33-region" className="block text-xs font-semibold text-slate-700">
            Residency Region
          </label>
          <input
            id="r33-region"
            type="text"
            required
            value={residencyRegion}
            onChange={(e) => setResidencyRegion(e.target.value)}
            placeholder="eu-central-1"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-end gap-3">
          <div className="flex-1">
            <label htmlFor="r33-retention" className="block text-xs font-semibold text-slate-700">
              Retention Days
            </label>
            <input
              id="r33-retention"
              type="number"
              min={1}
              max={3650}
              required
              value={retentionDays}
              onChange={(e) => setRetentionDays(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
            />
          </div>
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Pack'}
          </button>
        </div>
      </form>

      <div aria-label="i18n compliance packs list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading regional compliance packs...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No regional compliance packs configured yet. Create one above.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Locale</th>
                  <th scope="col" className="px-4 py-3">Regime &amp; Region</th>
                  <th scope="col" className="px-4 py-3">Retention</th>
                  <th scope="col" className="px-4 py-3">Status &amp; Ver</th>
                  <th scope="col" className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-200 bg-white">
                {items.map((item) => {
                  const isEditing = editingId === item.id;
                  const isBusy = busyId === item.id;
                  const isRtl =
                    item.rtl ?? /^(ar|he|fa|ur)\b/i.test(item.locale || '');
                  return (
                    <tr key={item.id} className="hover:bg-slate-50">
                      <td className="px-4 py-3 font-medium text-slate-900">
                        <div className="flex items-center gap-2">
                          <span>{item.locale}</span>
                          <span className="rounded bg-slate-100 px-1.5 py-0.5 text-[11px] font-mono text-slate-600">
                            {isRtl ? 'RTL' : 'LTR'}
                          </span>
                        </div>
                        <div className="font-mono text-xs text-slate-400">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        <div className="font-medium text-slate-800">{item.complianceRegime}</div>
                        <div className="text-xs text-slate-500">{item.residencyRegion}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <div>
                            <label htmlFor={`r33-retention-${item.id}`} className="sr-only">
                              Retention days
                            </label>
                            <input
                              id={`r33-retention-${item.id}`}
                              type="number"
                              min={1}
                              max={3650}
                              value={editRetentionDays}
                              onChange={(e) => setEditRetentionDays(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </div>
                        ) : (
                          <span className="text-slate-800">{item.retentionDays} days</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <div>
                            <label htmlFor={`r33-status-${item.id}`} className="sr-only">
                              Compliance pack status
                            </label>
                            <select
                              id={`r33-status-${item.id}`}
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
                          </div>
                        ) : (
                          <div>
                            <span className="font-semibold text-slate-800">{item.status}</span>
                            <span className="ml-2 font-mono text-xs text-slate-500">v{item.version ?? 0}</span>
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
