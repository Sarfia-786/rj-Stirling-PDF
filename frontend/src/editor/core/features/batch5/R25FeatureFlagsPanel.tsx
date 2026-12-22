import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch5Fetch,
  Batch5ApiError,
  extractList,
  getUiStatusBadgeClasses,
  type Batch5AuthConfig,
  type Batch5UiStatus,
} from './batch5Api';

const ENDPOINT = '/api/v2/rj_stirling_pdf/r16-feature-flags-controlled-rollout-sdk';

export interface FeatureFlagRecord {
  id: string;
  flagKey: string;
  description: string;
  enabled: boolean;
  rolloutPercentage: number;
  variants: string[] | Record<string, unknown> | string;
  version: number;
  updatedAt?: string;
}

interface R25FeatureFlagsPanelProps {
  auth: Batch5AuthConfig;
}

function formatVariants(variants: string[] | Record<string, unknown> | string | undefined): string {
  if (!variants) return 'default';
  if (Array.isArray(variants)) {
    return variants.join(', ');
  }
  if (typeof variants === 'string') {
    return variants;
  }
  return JSON.stringify(variants);
}

export function R25FeatureFlagsPanel({ auth }: R25FeatureFlagsPanelProps) {
  const [flags, setFlags] = useState<FeatureFlagRecord[]>([]);
  const [uiStatus, setUiStatus] = useState<Batch5UiStatus>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading feature flags...');
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [flagKey, setFlagKey] = useState<string>('pdf-streaming-v2');
  const [description, setDescription] = useState<string>('Enable chunked streaming PDF pipeline');
  const [enabled, setEnabled] = useState<boolean>(true);
  const [rolloutPercentage, setRolloutPercentage] = useState<string>('25');
  const [variantsInput, setVariantsInput] = useState<string>('control, streaming-v2');
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Edit form state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editExpectedVersion, setEditExpectedVersion] = useState<string>('0');
  const [editEnabled, setEditEnabled] = useState<boolean>(true);
  const [editRolloutPercentage, setEditRolloutPercentage] = useState<string>('50');

  const evaluateFlagsStatus = useCallback(
    (list: FeatureFlagRecord[], apiDegraded: boolean): { status: Batch5UiStatus; msg: string } => {
      if (apiDegraded) {
        return {
          status: 'degraded',
          msg: `Feature flag evaluation running in degraded fallback mode (${list.length} flags loaded).`,
        };
      }
      if (list.length === 0) {
        return {
          status: 'empty',
          msg: 'No feature flags configured for this tenant yet.',
        };
      }
      const enabledCount = list.filter((f) => f.enabled).length;
      return {
        status: 'active',
        msg: `${list.length} feature ${list.length === 1 ? 'flag' : 'flags'} loaded (${enabledCount} enabled).`,
      };
    },
    []
  );

  const loadFlags = useCallback(
    async (preserveSuccess = false) => {
      setUiStatus('loading');
      setErrorBanner(null);
      try {
        const res = await batch5Fetch<unknown>(ENDPOINT, auth, { method: 'GET' });
        const list = extractList<FeatureFlagRecord>(res.data);
        setFlags(list);
        setLastCorrelationId(res.correlationId);
        if (!preserveSuccess) {
          const next = evaluateFlagsStatus(list, res.degraded);
          setUiStatus(next.status);
          setStatusMessage(next.msg);
        }
      } catch (err) {
        if (err instanceof Batch5ApiError) {
          setLastCorrelationId(err.correlationId);
          setErrorBanner(`[${err.code}] ${err.message}`);
          setUiStatus(err.degraded ? 'degraded' : 'error');
          setStatusMessage(err.degraded ? 'Feature flag SDK service degraded.' : 'Failed to load feature flags.');
        } else {
          setErrorBanner('Unexpected error loading feature flags.');
          setUiStatus('error');
          setStatusMessage('Failed to load feature flags.');
        }
      }
    },
    [auth, evaluateFlagsStatus]
  );

  useEffect(() => {
    void loadFlags(false);
  }, [loadFlags]);

  const handleCreate = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setSubmitting(true);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const variants = variantsInput
        .split(',')
        .map((v) => v.trim())
        .filter((v) => v.length > 0);
      const payload = {
        flagKey: flagKey.trim(),
        description: description.trim(),
        enabled,
        rolloutPercentage: Number(rolloutPercentage),
        variants,
      };
      const res = await batch5Fetch<FeatureFlagRecord>(ENDPOINT, auth, {
        method: 'POST',
        body: payload,
      });
      setLastCorrelationId(res.correlationId);
      setStatusMessage(
        `Created feature flag "${payload.flagKey}" (${payload.rolloutPercentage}% rollout).`
      );
      await loadFlags(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to create feature flag.');
        setUiStatus('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (flag: FeatureFlagRecord) => {
    setEditingId(flag.id);
    setEditExpectedVersion(String(flag.version ?? 0));
    setEditEnabled(Boolean(flag.enabled));
    setEditRolloutPercentage(String(flag.rolloutPercentage ?? 0));
  };

  const handleUpdate = async (e: FormEvent<HTMLFormElement>, id: string) => {
    e.preventDefault();
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        expectedVersion: Number(editExpectedVersion),
        enabled: editEnabled,
        rolloutPercentage: Number(editRolloutPercentage),
      };
      const res = await batch5Fetch<FeatureFlagRecord>(
        `${ENDPOINT}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: payload,
        }
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(
        `Updated feature flag "${id}" (enabled=${String(payload.enabled)}, rollout=${payload.rolloutPercentage}%).`
      );
      await loadFlags(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to update feature flag.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const res = await batch5Fetch<void>(`${ENDPOINT}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setLastCorrelationId(res.correlationId);
      if (editingId === id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted feature flag "${id}".`);
      await loadFlags(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to delete feature flag.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r25-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-start justify-between gap-4 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r25-heading" className="text-xl font-semibold text-slate-900">
            R43-F25: R16 Feature Flags &amp; Controlled Rollout SDK
          </h2>
          <p className="mt-1 text-sm text-slate-600">
            Manage tenant-scoped feature flags, deterministic percentage rollouts, and experiment variants.
          </p>
        </div>
        <div className="flex items-center gap-3">
          <span
            role="status"
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-3 py-1 text-xs font-semibold uppercase tracking-wide ${getUiStatusBadgeClasses(uiStatus)}`}
          >
            State: {uiStatus}
          </span>
          <button
            type="button"
            onClick={() => void loadFlags(false)}
            disabled={uiStatus === 'loading'}
            className="rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </header>

      <div
        role="status"
        aria-live="polite"
        className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-slate-50 px-4 py-2.5 text-sm text-slate-700"
      >
        <span>{statusMessage}</span>
        {lastCorrelationId && (
          <span className="font-mono text-xs text-slate-500">
            Correlation: {lastCorrelationId}
          </span>
        )}
      </div>

      {errorBanner && (
        <div
          role="alert"
          aria-live="assertive"
          className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800"
        >
          {errorBanner}
        </div>
      )}

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create feature flag"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-5"
      >
        <div className="md:col-span-5">
          <h3 className="text-sm font-semibold text-slate-800">Create Feature Flag</h3>
        </div>
        <div>
          <label htmlFor="r25-key" className="block text-xs font-medium text-slate-700">
            Flag Key
          </label>
          <input
            id="r25-key"
            type="text"
            required
            value={flagKey}
            onChange={(e) => setFlagKey(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-2">
          <label htmlFor="r25-desc" className="block text-xs font-medium text-slate-700">
            Description
          </label>
          <input
            id="r25-desc"
            type="text"
            required
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r25-rollout" className="block text-xs font-medium text-slate-700">
            Rollout % (0-100)
          </label>
          <input
            id="r25-rollout"
            type="number"
            min={0}
            max={100}
            required
            value={rolloutPercentage}
            onChange={(e) => setRolloutPercentage(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r25-variants" className="block text-xs font-medium text-slate-700">
            Variants (comma-separated)
          </label>
          <input
            id="r25-variants"
            type="text"
            value={variantsInput}
            onChange={(e) => setVariantsInput(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-5 flex flex-wrap items-center justify-between gap-4">
          <label className="inline-flex items-center gap-2 text-sm text-slate-700">
            <input
              type="checkbox"
              checked={enabled}
              onChange={(e) => setEnabled(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600"
            />
            <span>Flag Enabled Immediately</span>
          </label>
          <button
            type="submit"
            disabled={submitting}
            className="rounded-lg bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Feature Flag'}
          </button>
        </div>
      </form>

      {uiStatus === 'loading' && flags.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading feature flags...
        </div>
      ) : flags.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No feature flags configured yet. Create a flag above to control gradual rollouts.
        </div>
      ) : (
        <div className="overflow-x-auto rounded-lg border border-slate-200">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-4 py-3">Flag Key / Description</th>
                <th scope="col" className="px-4 py-3">Rollout</th>
                <th scope="col" className="px-4 py-3">Variants</th>
                <th scope="col" className="px-4 py-3">Version</th>
                <th scope="col" className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-200 bg-white">
              {flags.map((flag) => {
                const isEditing = editingId === flag.id;
                return (
                  <tr key={flag.id}>
                    <td className="px-4 py-3">
                      <div className="flex items-center gap-2">
                        <span className="font-mono font-medium text-slate-900">{flag.flagKey}</span>
                        <span
                          className={`inline-flex rounded-full px-2 py-0.5 text-xs font-semibold ${
                            flag.enabled
                              ? 'bg-emerald-100 text-emerald-800'
                              : 'bg-slate-200 text-slate-700'
                          }`}
                        >
                          {flag.enabled ? 'ON' : 'OFF'}
                        </span>
                      </div>
                      <div className="text-xs text-slate-500">{flag.description}</div>
                    </td>
                    <td className="px-4 py-3">
                      <div className="flex items-center gap-2">
                        <div
                          className="h-2 w-20 overflow-hidden rounded-full bg-slate-200"
                          role="progressbar"
                          aria-valuenow={flag.rolloutPercentage}
                          aria-valuemin={0}
                          aria-valuemax={100}
                          aria-label={`Rollout percentage for ${flag.flagKey}`}
                        >
                          <div
                            className="h-full bg-indigo-600"
                            style={{ width: `${Math.min(100, Math.max(0, flag.rolloutPercentage))}%` }}
                          />
                        </div>
                        <span className="text-xs font-medium text-slate-700">{flag.rolloutPercentage}%</span>
                      </div>
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-600">
                      {formatVariants(flag.variants)}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-600">v{flag.version ?? 0}</td>
                    <td className="px-4 py-3 text-right">
                      {isEditing ? (
                        <form
                          onSubmit={(e) => void handleUpdate(e, flag.id)}
                          aria-label={`Update feature flag ${flag.flagKey}`}
                          className="flex flex-wrap items-center justify-end gap-2"
                        >
                          <label className="sr-only" htmlFor={`r25-ver-${flag.id}`}>Expected Version</label>
                          <input
                            id={`r25-ver-${flag.id}`}
                            type="number"
                            value={editExpectedVersion}
                            onChange={(e) => setEditExpectedVersion(e.target.value)}
                            title="Expected Version"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="inline-flex items-center gap-1 text-xs text-slate-700">
                            <input
                              type="checkbox"
                              checked={editEnabled}
                              onChange={(e) => setEditEnabled(e.target.checked)}
                              className="h-3.5 w-3.5 rounded border-slate-300 text-indigo-600"
                            />
                            <span>Enabled</span>
                          </label>
                          <label className="sr-only" htmlFor={`r25-pct-${flag.id}`}>Rollout Percentage</label>
                          <input
                            id={`r25-pct-${flag.id}`}
                            type="number"
                            min={0}
                            max={100}
                            value={editRolloutPercentage}
                            onChange={(e) => setEditRolloutPercentage(e.target.value)}
                            title="Rollout Percentage"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <button
                            type="submit"
                            disabled={busyId === flag.id}
                            className="rounded bg-indigo-600 px-2.5 py-1 text-xs font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
                          >
                            Save
                          </button>
                          <button
                            type="button"
                            onClick={() => setEditingId(null)}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Cancel
                          </button>
                        </form>
                      ) : (
                        <div className="flex justify-end gap-2">
                          <button
                            type="button"
                            onClick={() => startEdit(flag)}
                            disabled={busyId === flag.id}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Update
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleDelete(flag.id)}
                            disabled={busyId === flag.id}
                            className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                          >
                            Delete
                          </button>
                        </div>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

export default R25FeatureFlagsPanel;
