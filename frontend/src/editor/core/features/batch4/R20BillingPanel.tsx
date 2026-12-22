import { useState, useEffect, useCallback } from 'react';
import type { FormEvent } from 'react';
import {
  BATCH4_ENDPOINTS,
  batch4Fetch,
  extractList,
  getUiStateBadgeClasses,
  isBatch4ApiError,
} from './batch4Api';
import type { Batch4ApiError, Batch4AuthConfig, Batch4UiState } from './batch4Api';

export interface BillingAccountRecord {
  id: string;
  planTier: string;
  billingPeriod: string;
  monthlyQuotaUnits: number;
  usedUnits?: number;
  hardCapEnabled: boolean;
  stripeCustomerRef: string;
  version?: number;
  status?: string;
}

interface R20BillingPanelProps {
  auth: Batch4AuthConfig;
}

export default function R20BillingPanel({ auth }: R20BillingPanelProps) {
  const [items, setItems] = useState<BillingAccountRecord[]>([]);
  const [uiState, setUiState] = useState<Batch4UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading billing & metering plans...');
  const [apiError, setApiError] = useState<Batch4ApiError | null>(null);
  const [busy, setBusy] = useState<boolean>(false);

  // Create form state
  const [planTier, setPlanTier] = useState<string>('PRO');
  const [billingPeriod, setBillingPeriod] = useState<string>('2026-12');
  const [monthlyQuotaUnits, setMonthlyQuotaUnits] = useState<string>('10000');
  const [hardCapEnabled, setHardCapEnabled] = useState<boolean>(true);
  const [stripeCustomerRef, setStripeCustomerRef] = useState<string>('cus_stirling_demo');

  // Meter (PATCH) state
  const [meterId, setMeterId] = useState<string | null>(null);
  const [meterVersion, setMeterVersion] = useState<string>('1');
  const [deltaUnits, setDeltaUnits] = useState<string>('250');
  const [meterKey, setMeterKey] = useState<string>('pdf.ocr.pages');

  const loadBilling = useCallback(
    async (preserveSuccessMessage?: string) => {
      setBusy(true);
      setUiState('loading');
      setApiError(null);
      try {
        const res = await batch4Fetch<unknown>(BATCH4_ENDPOINTS.r20Billing, auth, {
          method: 'GET',
        });
        const list = extractList<BillingAccountRecord>(res.data);
        setItems(list);
        const hasQuotaCapReached = list.some(
          (b) =>
            b.hardCapEnabled &&
            typeof b.usedUnits === 'number' &&
            b.usedUnits >= b.monthlyQuotaUnits,
        );
        if (res.degraded || hasQuotaCapReached) {
          setUiState('degraded');
          setStatusMessage(
            hasQuotaCapReached
              ? 'One or more billing plans have reached their hard usage cap.'
              : 'Billing metering service is in degraded mode (Stripe sync delayed).',
          );
        } else if (preserveSuccessMessage) {
          setUiState('success');
          setStatusMessage(preserveSuccessMessage);
        } else if (list.length === 0) {
          setUiState('empty');
          setStatusMessage('No self-serve billing subscriptions found.');
        } else {
          setUiState('active');
          setStatusMessage(`Loaded ${list.length} billing plan${list.length === 1 ? '' : 's'}.`);
        }
      } catch (err) {
        if (isBatch4ApiError(err)) {
          setApiError(err);
          setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
          setStatusMessage(err.message);
        } else {
          setUiState('error');
          setStatusMessage('Failed to load billing plans.');
        }
      } finally {
        setBusy(false);
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadBilling();
  }, [loadBilling]);

  const handleCreate = async (e: FormEvent) => {
    e.preventDefault();
    if (!stripeCustomerRef.trim()) {
      setUiState('error');
      setStatusMessage('Stripe customer reference is required.');
      return;
    }
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<BillingAccountRecord>(BATCH4_ENDPOINTS.r20Billing, auth, {
        method: 'POST',
        body: {
          planTier: planTier.trim(),
          billingPeriod: billingPeriod.trim(),
          monthlyQuotaUnits: Math.max(1, Number.parseInt(monthlyQuotaUnits, 10) || 1000),
          hardCapEnabled,
          stripeCustomerRef: stripeCustomerRef.trim(),
        },
      });
      await loadBilling(`Provisioned ${planTier} plan for ${stripeCustomerRef.trim()}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to create billing plan.');
      }
      setBusy(false);
    }
  };

  const openMeterForm = (record: BillingAccountRecord) => {
    setMeterId(record.id);
    setMeterVersion(String(record.version ?? 1));
    setDeltaUnits('250');
    setMeterKey('pdf.ocr.pages');
  };

  const handleMeter = async (e: FormEvent) => {
    e.preventDefault();
    if (!meterId) return;
    setBusy(true);
    setApiError(null);
    const units = Number.parseInt(deltaUnits, 10) || 0;
    try {
      await batch4Fetch<BillingAccountRecord>(
        `${BATCH4_ENDPOINTS.r20Billing}/${encodeURIComponent(meterId)}/meter`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: Number.parseInt(meterVersion, 10) || 1,
            deltaUnits: units,
            meterKey: meterKey.trim(),
          },
        },
      );
      const targetId = meterId;
      setMeterId(null);
      await loadBilling(`Recorded ${units} usage units (${meterKey.trim()}) on plan ${targetId}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to record usage metering delta.');
      }
      setBusy(false);
    }
  };

  const handleDelete = async (id: string) => {
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<void>(`${BATCH4_ENDPOINTS.r20Billing}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      if (meterId === id) {
        setMeterId(null);
      }
      await loadBilling(`Deleted billing subscription ${id}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to delete billing subscription.');
      }
      setBusy(false);
    }
  };

  return (
    <section
      aria-labelledby="r20-heading"
      aria-busy={busy}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r20-heading" className="text-lg font-semibold text-slate-900">
            R43-F20: Stripe/Usage Metering &amp; Self-Serve Billing
          </h2>
          <p className="text-sm text-slate-600">
            Provision subscription tiers, enforce hard caps, and post metered usage deltas.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            role="status"
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-medium uppercase tracking-wide ${getUiStateBadgeClasses(uiState)}`}
          >
            {uiState}
          </span>
          <button
            type="button"
            onClick={() => void loadBilling()}
            disabled={busy}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </div>

      {uiState === 'error' || uiState === 'degraded' ? (
        <div
          role="alert"
          className={`rounded-lg border p-3 text-sm ${
            uiState === 'degraded'
              ? 'border-amber-300 bg-amber-50 text-amber-900'
              : 'border-red-200 bg-red-50 text-red-800'
          }`}
        >
          <p className="font-medium">{statusMessage}</p>
          {apiError && (
            <p className="mt-1 text-xs opacity-80">
              HTTP {apiError.status} ({apiError.code}) · Correlation ID: {apiError.correlationId}
            </p>
          )}
        </div>
      ) : (
        <div role="status" aria-live="polite" className="text-xs text-slate-600">
          {statusMessage}
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Create billing plan"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-5"
      >
        <div>
          <label htmlFor="r20-plan-tier" className="block text-xs font-medium text-slate-700">
            Plan Tier
          </label>
          <select
            id="r20-plan-tier"
            value={planTier}
            onChange={(e) => setPlanTier(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          >
            <option value="FREE">FREE</option>
            <option value="PRO">PRO</option>
            <option value="TEAM">TEAM</option>
            <option value="ENTERPRISE">ENTERPRISE</option>
          </select>
        </div>

        <div>
          <label htmlFor="r20-period" className="block text-xs font-medium text-slate-700">
            Billing Period
          </label>
          <input
            id="r20-period"
            type="text"
            required
            value={billingPeriod}
            onChange={(e) => setBillingPeriod(e.target.value)}
            placeholder="2026-12"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r20-quota" className="block text-xs font-medium text-slate-700">
            Monthly Quota Units
          </label>
          <input
            id="r20-quota"
            type="number"
            min={1}
            required
            value={monthlyQuotaUnits}
            onChange={(e) => setMonthlyQuotaUnits(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r20-stripe-ref" className="block text-xs font-medium text-slate-700">
            Stripe Customer Ref
          </label>
          <input
            id="r20-stripe-ref"
            type="text"
            required
            value={stripeCustomerRef}
            onChange={(e) => setStripeCustomerRef(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>

        <div className="flex flex-col justify-between gap-2">
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={hardCapEnabled}
              onChange={(e) => setHardCapEnabled(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600"
            />
            Hard Cap Enabled
          </label>
          <button
            type="submit"
            disabled={busy}
            className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            Create Plan
          </button>
        </div>
      </form>

      {meterId && (
        <form
          onSubmit={handleMeter}
          aria-label="Record metered usage"
          className="grid grid-cols-1 gap-3 rounded-lg border border-indigo-200 bg-indigo-50 p-4 md:grid-cols-4"
        >
          <div>
            <label htmlFor="r20-meter-key" className="block text-xs font-medium text-indigo-900">
              Meter Key ({meterId})
            </label>
            <input
              id="r20-meter-key"
              type="text"
              required
              value={meterKey}
              onChange={(e) => setMeterKey(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r20-delta" className="block text-xs font-medium text-indigo-900">
              Delta Units
            </label>
            <input
              id="r20-delta"
              type="number"
              required
              value={deltaUnits}
              onChange={(e) => setDeltaUnits(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r20-meter-ver" className="block text-xs font-medium text-indigo-900">
              Expected Version
            </label>
            <input
              id="r20-meter-ver"
              type="number"
              min={1}
              required
              value={meterVersion}
              onChange={(e) => setMeterVersion(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div className="flex items-end gap-2">
            <button
              type="submit"
              disabled={busy}
              className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
            >
              Post Usage
            </button>
            <button
              type="button"
              onClick={() => setMeterId(null)}
              className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-700 hover:bg-slate-50"
            >
              Cancel
            </button>
          </div>
        </form>
      )}

      {uiState === 'loading' && items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading billing subscriptions...
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No billing plans active. Provision a self-serve plan above.
        </div>
      ) : (
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Plan / Period</th>
                <th scope="col" className="px-3 py-2">Usage / Quota</th>
                <th scope="col" className="px-3 py-2">Hard Cap</th>
                <th scope="col" className="px-3 py-2">Stripe Ref / Ver</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {items.map((item) => (
                <tr key={item.id}>
                  <td className="px-3 py-2 font-medium text-slate-900">
                    {item.planTier} · {item.billingPeriod}
                    <div className="text-xs font-normal text-slate-500">{item.id}</div>
                  </td>
                  <td className="px-3 py-2 text-slate-700">
                    {item.usedUnits ?? 0} / {item.monthlyQuotaUnits} units
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-700">
                    {item.hardCapEnabled ? 'Enabled' : 'Soft (Overage)'}
                  </td>
                  <td className="px-3 py-2 font-mono text-xs text-slate-700">
                    {item.stripeCustomerRef} (v{item.version ?? 1})
                  </td>
                  <td className="px-3 py-2 text-right">
                    <div className="inline-flex gap-2">
                      <button
                        type="button"
                        onClick={() => openMeterForm(item)}
                        disabled={busy}
                        className="rounded border border-indigo-200 bg-indigo-50 px-2 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100 disabled:opacity-50"
                      >
                        Meter Usage
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleDelete(item.id)}
                        disabled={busy}
                        className="rounded border border-red-200 bg-red-50 px-2 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                      >
                        Delete
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
