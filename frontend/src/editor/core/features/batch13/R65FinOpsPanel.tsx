import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch13AuthConfig,
  Batch13UiState,
  Batch13UsageMetrics,
  FinOpsTelemetryRecord,
  R65_ENDPOINT,
  finOpsTelemetryApi,
  getUiStateBadgeClasses,
  isBatch13ApiError,
} from './batch13Api';

interface R65FinOpsPanelProps {
  auth: Batch13AuthConfig;
}

const BILLING_DIMENSION_OPTIONS = [
  'PAGE_COUNT',
  'COMPUTE_SECOND',
  'STORAGE_GB_MONTH',
  'API_REQUEST_UNIT',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R65FinOpsPanel({ auth }: R65FinOpsPanelProps) {
  const [items, setItems] = useState<FinOpsTelemetryRecord[]>([]);
  const [usage, setUsage] = useState<Batch13UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch13UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [meterName, setMeterName] = useState<string>('enterprise-pages-meter');
  const [billingDimension, setBillingDimension] = useState<string>('PAGE_COUNT');
  const [monthlyQuotaUnits, setMonthlyQuotaUnits] = useState<string>('250000');
  const [enforceSoftCapAlert, setEnforceSoftCapAlert] = useState<boolean>(true);
  const [exportOtelMetrics, setExportOtelMetrics] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editBillingDimension, setEditBillingDimension] = useState<string>('PAGE_COUNT');
  const [editMonthlyQuotaUnits, setEditMonthlyQuotaUnits] = useState<string>('250000');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await finOpsTelemetryApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'FinOps telemetry service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
        try {
          const usageRes = await finOpsTelemetryApi.getUsage(auth);
          setUsage(usageRes.data);
        } catch {
          setUsage(null);
        }
      } catch (err) {
        if (isBatch13ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load FinOps telemetry meters.',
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
    const parsedQuota = Number.parseInt(monthlyQuotaUnits, 10);

    if (!meterName.trim()) {
      setErrorMessage('Meter name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedQuota) || parsedQuota < 1 || parsedQuota > 100000000) {
      setErrorMessage('Monthly quota units must be an integer between 1 and 100000000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await finOpsTelemetryApi.create(auth, {
        meterName: meterName.trim(),
        billingDimension,
        monthlyQuotaUnits: parsedQuota,
        enforceSoftCapAlert,
        exportOtelMetrics,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created FinOps telemetry meter "${meterName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create FinOps telemetry meter.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: FinOpsTelemetryRecord) => {
    setEditingId(item.id);
    setEditBillingDimension(item.billingDimension || 'PAGE_COUNT');
    setEditMonthlyQuotaUnits(String(item.monthlyQuotaUnits ?? 250000));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: FinOpsTelemetryRecord) => {
    const parsedQuota = Number.parseInt(editMonthlyQuotaUnits, 10);
    if (!Number.isFinite(parsedQuota) || parsedQuota < 1 || parsedQuota > 100000000) {
      setErrorMessage('Monthly quota units must be an integer between 1 and 100000000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await finOpsTelemetryApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        billingDimension: editBillingDimension,
        monthlyQuotaUnits: parsedQuota,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated FinOps telemetry meter "${item.meterName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update FinOps telemetry meter.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: FinOpsTelemetryRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await finOpsTelemetryApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted FinOps telemetry meter "${item.meterName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete FinOps telemetry meter.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r65-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r65-heading" className="text-lg font-semibold text-slate-900">
            R43-F65 — R07 Usage Metering &amp; FinOps Telemetry
          </h2>
          <p className="font-mono text-xs text-slate-500">{R65_ENDPOINT}</p>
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

      {usage && (
        <dl
          aria-label="FinOps usage summary"
          className="grid grid-cols-2 gap-3 rounded-lg border border-indigo-100 bg-indigo-50/50 p-4 text-xs sm:grid-cols-4"
        >
          <div>
            <dt className="font-semibold uppercase text-slate-500">Total Meters</dt>
            <dd className="mt-1 font-mono text-sm font-bold text-slate-900">
              {usage.totalRecords ?? items.length}
            </dd>
          </div>
          <div>
            <dt className="font-semibold uppercase text-slate-500">Active Meters</dt>
            <dd className="mt-1 font-mono text-sm font-bold text-slate-900">
              {usage.activeRecords ?? items.filter((i) => i.status === 'ACTIVE').length}
            </dd>
          </div>
          <div>
            <dt className="font-semibold uppercase text-slate-500">Requests (1h)</dt>
            <dd className="mt-1 font-mono text-sm font-bold text-slate-900">
              {usage.requestsLastHour ?? 0}
            </dd>
          </div>
          <div>
            <dt className="font-semibold uppercase text-slate-500">Quota Limit</dt>
            <dd className="mt-1 font-mono text-sm font-bold text-slate-900">
              {usage.quotaLimit ?? '—'}
            </dd>
          </div>
        </dl>
      )}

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
        aria-label="Create FinOps telemetry meter"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r65-meter-name" className="block text-xs font-semibold text-slate-700">
            Meter Name
          </label>
          <input
            id="r65-meter-name"
            type="text"
            required
            value={meterName}
            onChange={(e) => setMeterName(e.target.value)}
            placeholder="enterprise-pages-meter"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r65-billing-dimension" className="block text-xs font-semibold text-slate-700">
            Billing Dimension
          </label>
          <select
            id="r65-billing-dimension"
            value={billingDimension}
            onChange={(e) => setBillingDimension(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {BILLING_DIMENSION_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r65-monthly-quota" className="block text-xs font-semibold text-slate-700">
            Monthly Quota Units (1–100000000)
          </label>
          <input
            id="r65-monthly-quota"
            type="number"
            min={1}
            max={100000000}
            required
            value={monthlyQuotaUnits}
            onChange={(e) => setMonthlyQuotaUnits(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r65-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r65-status"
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

        <div className="flex flex-wrap items-center gap-6 md:col-span-2 md:justify-between">
          <div className="flex flex-wrap items-center gap-5">
            <label htmlFor="r65-soft-cap" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r65-soft-cap"
                type="checkbox"
                checked={enforceSoftCapAlert}
                onChange={(e) => setEnforceSoftCapAlert(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Enforce Soft-Cap Alert
            </label>

            <label htmlFor="r65-otel-export" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r65-otel-export"
                type="checkbox"
                checked={exportOtelMetrics}
                onChange={(e) => setExportOtelMetrics(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Export OpenTelemetry Metrics
            </label>
          </div>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Meter'}
          </button>
        </div>
      </form>

      <div aria-label="FinOps telemetry meters list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading FinOps telemetry meters...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No FinOps telemetry meters configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Meter Name</th>
                  <th scope="col" className="px-4 py-3">Billing Dimension</th>
                  <th scope="col" className="px-4 py-3">Monthly Quota</th>
                  <th scope="col" className="px-4 py-3">Alerts &amp; Export</th>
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
                        <div>{item.meterName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r65-edit-dimension-${item.id}`} className="sr-only">
                              Billing dimension
                            </label>
                            <select
                              id={`r65-edit-dimension-${item.id}`}
                              value={editBillingDimension}
                              onChange={(e) => setEditBillingDimension(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {BILLING_DIMENSION_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.billingDimension}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r65-edit-quota-${item.id}`} className="sr-only">
                              Monthly quota units
                            </label>
                            <input
                              id={`r65-edit-quota-${item.id}`}
                              type="number"
                              min={1}
                              max={100000000}
                              value={editMonthlyQuotaUnits}
                              onChange={(e) => setEditMonthlyQuotaUnits(e.target.value)}
                              className="w-28 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.monthlyQuotaUnits}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.enforceSoftCapAlert ? 'soft-cap' : 'no-cap'}
                        {item.exportOtelMetrics ? ' · otel' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r65-edit-status-${item.id}`} className="sr-only">
                              Meter status
                            </label>
                            <select
                              id={`r65-edit-status-${item.id}`}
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
