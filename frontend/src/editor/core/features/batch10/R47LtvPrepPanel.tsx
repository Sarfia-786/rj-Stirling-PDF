import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch10AuthConfig,
  Batch10UiState,
  LtvPrepRecord,
  R47_ENDPOINT,
  getUiStateBadgeClasses,
  isBatch10ApiError,
  ltvPrepApi,
} from './batch10Api';

interface R47LtvPrepPanelProps {
  auth: Batch10AuthConfig;
}

const SIGNATURE_STANDARD_OPTIONS = ['PAdES-B-LTA', 'PAdES-B-LT', 'PAdES-B-T', 'PAdES-B-B'];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'VERIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R47LtvPrepPanel({ auth }: R47LtvPrepPanelProps) {
  const [items, setItems] = useState<LtvPrepRecord[]>([]);
  const [uiState, setUiState] = useState<Batch10UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [profileName, setProfileName] = useState<string>('eu-eidas-ltv-default');
  const [signatureStandard, setSignatureStandard] = useState<string>('PAdES-B-LTA');
  const [tsaUrl, setTsaUrl] = useState<string>('https://timestamp.example.org/tsa');
  const [embedOcsp, setEmbedOcsp] = useState<boolean>(true);
  const [embedCrl, setEmbedCrl] = useState<boolean>(true);
  const [lockAcroFormFields, setLockAcroFormFields] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editSignatureStandard, setEditSignatureStandard] = useState<string>('PAdES-B-LTA');
  const [editTsaUrl, setEditTsaUrl] = useState<string>('');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await ltvPrepApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'LTV prep service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load LTV prep profiles.',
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
    if (!profileName.trim()) {
      setErrorMessage('Profile name is required.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await ltvPrepApi.create(auth, {
        profileName: profileName.trim(),
        signatureStandard,
        tsaUrl: tsaUrl.trim(),
        embedOcsp,
        embedCrl,
        lockAcroFormFields,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created LTV prep profile "${profileName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create LTV prep profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: LtvPrepRecord) => {
    setEditingId(item.id);
    setEditSignatureStandard(item.signatureStandard || 'PAdES-B-LTA');
    setEditTsaUrl(item.tsaUrl || '');
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: LtvPrepRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await ltvPrepApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        signatureStandard: editSignatureStandard,
        tsaUrl: editTsaUrl.trim(),
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated LTV prep profile "${item.profileName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update LTV prep profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: LtvPrepRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await ltvPrepApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted LTV prep profile "${item.profileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch10ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete LTV prep profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r47-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r47-heading" className="text-lg font-semibold text-slate-900">
            R43-F47 — R33 Pre-Sign AcroForm &amp; LTV Prep
          </h2>
          <p className="font-mono text-xs text-slate-500">{R47_ENDPOINT}</p>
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
        aria-label="Create pre-sign AcroForm and LTV prep profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r47-profile-name" className="block text-xs font-semibold text-slate-700">
            Profile Name
          </label>
          <input
            id="r47-profile-name"
            type="text"
            required
            value={profileName}
            onChange={(e) => setProfileName(e.target.value)}
            placeholder="eu-eidas-ltv-default"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r47-standard" className="block text-xs font-semibold text-slate-700">
            Signature Standard
          </label>
          <select
            id="r47-standard"
            value={signatureStandard}
            onChange={(e) => setSignatureStandard(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SIGNATURE_STANDARD_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r47-tsa-url" className="block text-xs font-semibold text-slate-700">
            TSA Endpoint URL
          </label>
          <input
            id="r47-tsa-url"
            type="url"
            value={tsaUrl}
            onChange={(e) => setTsaUrl(e.target.value)}
            placeholder="https://timestamp.example.org/tsa"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r47-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r47-status"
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
          <label htmlFor="r47-embed-ocsp" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r47-embed-ocsp"
              type="checkbox"
              checked={embedOcsp}
              onChange={(e) => setEmbedOcsp(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed OCSP
          </label>
          <label htmlFor="r47-embed-crl" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r47-embed-crl"
              type="checkbox"
              checked={embedCrl}
              onChange={(e) => setEmbedCrl(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed CRL
          </label>
          <label htmlFor="r47-lock-fields" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r47-lock-fields"
              type="checkbox"
              checked={lockAcroFormFields}
              onChange={(e) => setLockAcroFormFields(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Lock AcroForm Fields
          </label>
        </div>

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create LTV Profile'}
          </button>
        </div>
      </form>

      <div aria-label="LTV prep profiles list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading LTV prep profiles...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No LTV prep profiles configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Profile Name</th>
                  <th scope="col" className="px-4 py-3">Standard</th>
                  <th scope="col" className="px-4 py-3">TSA URL</th>
                  <th scope="col" className="px-4 py-3">Flags</th>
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
                        <div>{item.profileName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r47-edit-std-${item.id}`} className="sr-only">
                              Signature standard
                            </label>
                            <select
                              id={`r47-edit-std-${item.id}`}
                              value={editSignatureStandard}
                              onChange={(e) => setEditSignatureStandard(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {SIGNATURE_STANDARD_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.signatureStandard}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r47-edit-tsa-${item.id}`} className="sr-only">
                              TSA URL
                            </label>
                            <input
                              id={`r47-edit-tsa-${item.id}`}
                              type="url"
                              value={editTsaUrl}
                              onChange={(e) => setEditTsaUrl(e.target.value)}
                              className="w-48 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono">{item.tsaUrl || '—'}</span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.embedOcsp ? 'OCSP' : 'No OCSP'}
                        {' · '}
                        {item.embedCrl ? 'CRL' : 'No CRL'}
                        {' · '}
                        {item.lockAcroFormFields ? 'Locked' : 'Unlocked'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r47-edit-status-${item.id}`} className="sr-only">
                              Profile status
                            </label>
                            <select
                              id={`r47-edit-status-${item.id}`}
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
