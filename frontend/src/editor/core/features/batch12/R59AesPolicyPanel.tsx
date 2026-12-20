import React, { useCallback, useEffect, useState } from 'react';
import {
  AesPolicyRecord,
  Batch12AuthConfig,
  Batch12UiState,
  R59_ENDPOINT,
  aesPolicyApi,
  getUiStateBadgeClasses,
  isBatch12ApiError,
} from './batch12Api';

interface R59AesPolicyPanelProps {
  auth: Batch12AuthConfig;
}

const CIPHER_SUITE_OPTIONS = ['AES_256_R6', 'AES_256_R5', 'AES_128_R4', 'UNLOCK_ONLY'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R59AesPolicyPanel({ auth }: R59AesPolicyPanelProps) {
  const [items, setItems] = useState<AesPolicyRecord[]>([]);
  const [uiState, setUiState] = useState<Batch12UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [policyName, setPolicyName] = useState<string>('exec-board-aes256-r6');
  const [cipherSuite, setCipherSuite] = useState<string>('AES_256_R6');
  const [keyDerivationRounds, setKeyDerivationRounds] = useState<string>('100000');
  const [allowPrinting, setAllowPrinting] = useState<boolean>(true);
  const [allowCopyContent, setAllowCopyContent] = useState<boolean>(false);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editCipherSuite, setEditCipherSuite] = useState<string>('AES_256_R6');
  const [editRounds, setEditRounds] = useState<string>('100000');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await aesPolicyApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'AES-256 policy service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch12ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load AES-256 encryption policies.',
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
    const parsedRounds = Number.parseInt(keyDerivationRounds, 10);

    if (!policyName.trim()) {
      setErrorMessage('Policy name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedRounds) || parsedRounds < 1000 || parsedRounds > 1000000) {
      setErrorMessage('Key derivation rounds must be an integer between 1000 and 1000000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await aesPolicyApi.create(auth, {
        policyName: policyName.trim(),
        cipherSuite,
        keyDerivationRounds: parsedRounds,
        allowPrinting,
        allowCopyContent,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created AES policy "${policyName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create AES policy.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AesPolicyRecord) => {
    setEditingId(item.id);
    setEditCipherSuite(item.cipherSuite || 'AES_256_R6');
    setEditRounds(String(item.keyDerivationRounds ?? 100000));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: AesPolicyRecord) => {
    const parsedRounds = Number.parseInt(editRounds, 10);
    if (!Number.isFinite(parsedRounds) || parsedRounds < 1000 || parsedRounds > 1000000) {
      setErrorMessage('Key derivation rounds must be an integer between 1000 and 1000000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await aesPolicyApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        cipherSuite: editCipherSuite,
        keyDerivationRounds: parsedRounds,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated AES policy "${item.policyName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update AES policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: AesPolicyRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await aesPolicyApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted AES policy "${item.policyName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch12ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete AES policy.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r59-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r59-heading" className="text-lg font-semibold text-slate-900">
            R43-F59 — AES-256 Encryption &amp; Policy Unlocker
          </h2>
          <p className="font-mono text-xs text-slate-500">{R59_ENDPOINT}</p>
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
        aria-label="Create AES-256 encryption policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r59-policy-name" className="block text-xs font-semibold text-slate-700">
            Policy Name
          </label>
          <input
            id="r59-policy-name"
            type="text"
            required
            value={policyName}
            onChange={(e) => setPolicyName(e.target.value)}
            placeholder="exec-board-aes256-r6"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r59-cipher-suite" className="block text-xs font-semibold text-slate-700">
            Cipher Suite
          </label>
          <select
            id="r59-cipher-suite"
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
          <label htmlFor="r59-kdf-rounds" className="block text-xs font-semibold text-slate-700">
            Key Derivation Rounds (1000–1000000)
          </label>
          <input
            id="r59-kdf-rounds"
            type="number"
            min={1000}
            max={1000000}
            required
            value={keyDerivationRounds}
            onChange={(e) => setKeyDerivationRounds(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r59-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r59-status"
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
          <label htmlFor="r59-allow-printing" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r59-allow-printing"
              type="checkbox"
              checked={allowPrinting}
              onChange={(e) => setAllowPrinting(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Allow Printing
          </label>

          <label htmlFor="r59-allow-copy" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r59-allow-copy"
              type="checkbox"
              checked={allowCopyContent}
              onChange={(e) => setAllowCopyContent(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Allow Copy Content
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Policy'}
          </button>
        </div>
      </form>

      <div aria-label="AES-256 encryption policies list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading AES-256 encryption policies...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No AES-256 encryption policies configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Policy Name</th>
                  <th scope="col" className="px-4 py-3">Cipher Suite</th>
                  <th scope="col" className="px-4 py-3">KDF Rounds</th>
                  <th scope="col" className="px-4 py-3">Permissions</th>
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
                        <div>{item.policyName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r59-edit-cipher-${item.id}`} className="sr-only">
                              Cipher suite
                            </label>
                            <select
                              id={`r59-edit-cipher-${item.id}`}
                              value={editCipherSuite}
                              onChange={(e) => setEditCipherSuite(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {CIPHER_SUITE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.cipherSuite}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r59-edit-rounds-${item.id}`} className="sr-only">
                              Key derivation rounds
                            </label>
                            <input
                              id={`r59-edit-rounds-${item.id}`}
                              type="number"
                              min={1000}
                              max={1000000}
                              value={editRounds}
                              onChange={(e) => setEditRounds(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.keyDerivationRounds}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.allowPrinting ? 'print' : 'no-print'}
                        {item.allowCopyContent ? ' · copy' : ' · no-copy'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r59-edit-status-${item.id}`} className="sr-only">
                              Policy status
                            </label>
                            <select
                              id={`r59-edit-status-${item.id}`}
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
