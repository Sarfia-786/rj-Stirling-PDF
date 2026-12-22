import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch15AuthConfig,
  Batch15UiState,
  Batch15UsageMetrics,
  E2eeZipRecord,
  R75_ENDPOINT,
  e2eeZipApi,
  getUiStateBadgeClasses,
  isBatch15ApiError,
} from './batch15Api';

interface R75E2eeZipPanelProps {
  auth: Batch15AuthConfig;
}

const CIPHER_SUITE_OPTIONS = [
  'AES_256_GCM',
  'CHACHA20_POLY1305',
  'AES_256_GCM_HYBRID_ML_KEM',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R75E2eeZipPanel({ auth }: R75E2eeZipPanelProps) {
  const [items, setItems] = useState<E2eeZipRecord[]>([]);
  const [usage, setUsage] = useState<Batch15UsageMetrics | null>(null);
  const [uiState, setUiState] = useState<Batch15UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [archivePolicyName, setArchivePolicyName] = useState<string>('legal-vault-e2ee-zip');
  const [cipherSuite, setCipherSuite] = useState<string>('AES_256_GCM');
  const [kdfIterations, setKdfIterations] = useState<string>('210000');
  const [retentionDays, setRetentionDays] = useState<string>('365');
  const [zeroKnowledgeKeyWrap, setZeroKnowledgeKeyWrap] = useState<boolean>(true);
  const [includeAuditManifest, setIncludeAuditManifest] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editCipherSuite, setEditCipherSuite] = useState<string>('AES_256_GCM');
  const [editRetentionDays, setEditRetentionDays] = useState<string>('365');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await e2eeZipApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'E2EE batch archive service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load E2EE batch archive policies.',
          );
          setUiState('error');
        }
      }
    },
    [auth],
  );

  const loadUsage = useCallback(async () => {
    try {
      const res = await e2eeZipApi.getUsage(auth);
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
    const parsedIterations = Number.parseInt(kdfIterations, 10);
    const parsedRetention = Number.parseInt(retentionDays, 10);

    if (!archivePolicyName.trim()) {
      setErrorMessage('Archive policy name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedIterations) || parsedIterations < 10000 || parsedIterations > 2000000) {
      setErrorMessage('KDF iterations must be between 10000 and 2000000.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedRetention) || parsedRetention < 1 || parsedRetention > 3650) {
      setErrorMessage('Retention days must be between 1 and 3650.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await e2eeZipApi.create(auth, {
        archivePolicyName: archivePolicyName.trim(),
        cipherSuite,
        kdfIterations: parsedIterations,
        retentionDays: parsedRetention,
        zeroKnowledgeKeyWrap,
        includeAuditManifest,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created E2EE archive policy "${archivePolicyName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create E2EE archive policy.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: E2eeZipRecord) => {
    setEditingId(item.id);
    setEditCipherSuite(item.cipherSuite || 'AES_256_GCM');
    setEditRetentionDays(String(item.retentionDays ?? 365));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: E2eeZipRecord) => {
    const parsedRetention = Number.parseInt(editRetentionDays, 10);
    if (!Number.isFinite(parsedRetention) || parsedRetention < 1 || parsedRetention > 3650) {
      setErrorMessage('Retention days must be between 1 and 3650.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await e2eeZipApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        cipherSuite: editCipherSuite,
        retentionDays: parsedRetention,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated archive policy "${item.archivePolicyName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update E2EE archive policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: E2eeZipRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await e2eeZipApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted archive policy "${item.archivePolicyName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch15ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete E2EE archive policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r75-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r75-heading" className="text-lg font-semibold text-slate-900">
            R43-F75 — R08 E2EE Encrypted Batch Archive
          </h2>
          <p className="font-mono text-xs text-slate-500">{R75_ENDPOINT}</p>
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
        aria-label="Create E2EE batch archive policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r75-policy-name" className="block text-xs font-semibold text-slate-700">
            Archive Policy Name
          </label>
          <input
            id="r75-policy-name"
            type="text"
            required
            value={archivePolicyName}
            onChange={(e) => setArchivePolicyName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r75-cipher-suite" className="block text-xs font-semibold text-slate-700">
            Cipher Suite
          </label>
          <select
            id="r75-cipher-suite"
            value={cipherSuite}
            onChange={(e) => setCipherSuite(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {CIPHER_SUITE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r75-kdf-iterations" className="block text-xs font-semibold text-slate-700">
            KDF Iterations
          </label>
          <input
            id="r75-kdf-iterations"
            type="number"
            min={10000}
            max={2000000}
            step={1000}
            value={kdfIterations}
            onChange={(e) => setKdfIterations(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r75-retention-days" className="block text-xs font-semibold text-slate-700">
            Retention Days
          </label>
          <input
            id="r75-retention-days"
            type="number"
            min={1}
            max={3650}
            value={retentionDays}
            onChange={(e) => setRetentionDays(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r75-status" className="block text-xs font-semibold text-slate-700">
            Initial Status
          </label>
          <select
            id="r75-status"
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
              checked={zeroKnowledgeKeyWrap}
              onChange={(e) => setZeroKnowledgeKeyWrap(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Zero-Knowledge Key Wrap
          </label>
          <label className="inline-flex items-center gap-2 text-xs font-medium text-slate-700">
            <input
              type="checkbox"
              checked={includeAuditManifest}
              onChange={(e) => setIncludeAuditManifest(e.target.checked)}
              className="rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Include Audit Manifest
          </label>
        </div>

        <div className="flex items-end md:col-span-3">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white shadow-sm hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create E2EE Archive Policy'}
          </button>
        </div>
      </form>

      <div className="overflow-x-auto rounded-lg border border-slate-200">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-semibold uppercase tracking-wider text-slate-600">
            <tr>
              <th className="px-4 py-3">Policy</th>
              <th className="px-4 py-3">Cipher Suite</th>
              <th className="px-4 py-3">KDF Iter</th>
              <th className="px-4 py-3">Retention</th>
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
                    ? 'Loading E2EE batch archive policies...'
                    : 'No E2EE batch archive policies found for this tenant.'}
                </td>
              </tr>
            ) : (
              items.map((item) => {
                const isEditing = editingId === item.id;
                const isBusy = busyId === item.id;
                return (
                  <tr key={item.id}>
                    <td className="px-4 py-3 font-medium text-slate-900">{item.archivePolicyName}</td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {isEditing ? (
                        <select
                          aria-label={`Edit cipher suite for ${item.archivePolicyName}`}
                          value={editCipherSuite}
                          onChange={(e) => setEditCipherSuite(e.target.value)}
                          className="rounded border border-slate-300 px-2 py-1 text-xs"
                        >
                          {CIPHER_SUITE_OPTIONS.map((opt) => (
                            <option key={opt} value={opt}>
                              {opt}
                            </option>
                          ))}
                        </select>
                      ) : (
                        item.cipherSuite
                      )}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {item.kdfIterations.toLocaleString()}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-700">
                      {isEditing ? (
                        <input
                          aria-label={`Edit retention days for ${item.archivePolicyName}`}
                          type="number"
                          min={1}
                          max={3650}
                          value={editRetentionDays}
                          onChange={(e) => setEditRetentionDays(e.target.value)}
                          className="w-20 rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      ) : (
                        `${item.retentionDays}d`
                      )}
                    </td>
                    <td className="px-4 py-3 text-xs text-slate-600">
                      {item.zeroKnowledgeKeyWrap ? 'ZKWrap' : 'StdWrap'} ·{' '}
                      {item.includeAuditManifest ? 'Manifest' : 'NoManifest'}
                    </td>
                    <td className="px-4 py-3">
                      {isEditing ? (
                        <select
                          aria-label={`Edit status for ${item.archivePolicyName}`}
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
