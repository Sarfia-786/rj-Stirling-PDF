import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch9AuthConfig,
  Batch9UiState,
  R45_ENDPOINT,
  VeraPdfRecord,
  getUiStateBadgeClasses,
  isBatch9ApiError,
  veraPdfApi,
} from './batch9Api';

interface R45VeraPdfPanelProps {
  auth: Batch9AuthConfig;
}

const CONFORMANCE_OPTIONS = ['PDF/A-1b', 'PDF/A-2b', 'PDF/A-3b', 'PDF/A-4'];
const STATUS_OPTIONS = ['PENDING', 'VALIDATING', 'ACTIVE', 'CERTIFIED', 'DEGRADED', 'ARCHIVED'];

export default function R45VeraPdfPanel({ auth }: R45VeraPdfPanelProps) {
  const [items, setItems] = useState<VeraPdfRecord[]>([]);
  const [uiState, setUiState] = useState<Batch9UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [profileName, setProfileName] = useState<string>('archive-long-term-2b');
  const [conformanceLevel, setConformanceLevel] = useState<string>('PDF/A-2b');
  const [embedIccProfile, setEmbedIccProfile] = useState<boolean>(true);
  const [autoFixMinorIssues, setAutoFixMinorIssues] = useState<boolean>(true);
  const [strictValidation, setStrictValidation] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editConformance, setEditConformance] = useState<string>('PDF/A-2b');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await veraPdfApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'VeraPDF validation service responded in degraded mode; showing latest profiles.',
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
            err instanceof Error ? err.message : 'Failed to load VeraPDF PDF/A profiles.',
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
      const res = await veraPdfApi.create(auth, {
        profileName: profileName.trim(),
        conformanceLevel,
        embedIccProfile,
        autoFixMinorIssues,
        strictValidation,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created VeraPDF ${conformanceLevel} profile "${profileName.trim()}".`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create VeraPDF PDF/A profile.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: VeraPdfRecord) => {
    setEditingId(item.id);
    setEditConformance(item.conformanceLevel || 'PDF/A-2b');
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: VeraPdfRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await veraPdfApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        conformanceLevel: editConformance,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(
        `Updated VeraPDF profile "${item.profileName}" to ${editConformance} (${editStatus}).`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update VeraPDF PDF/A profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: VeraPdfRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await veraPdfApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted VeraPDF profile "${item.profileName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch9ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete VeraPDF PDF/A profile.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r45-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r45-heading" className="text-lg font-semibold text-slate-900">
            R43-F45 — VeraPDF-Certified PDF/A-1/2b/3b/4
          </h2>
          <p className="font-mono text-xs text-slate-500">{R45_ENDPOINT}</p>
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
        aria-label="Create VeraPDF PDF/A conformance profile"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r45-profile-name" className="block text-xs font-semibold text-slate-700">
            Profile Name
          </label>
          <input
            id="r45-profile-name"
            type="text"
            required
            value={profileName}
            onChange={(e) => setProfileName(e.target.value)}
            placeholder="archive-long-term-2b"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r45-conformance" className="block text-xs font-semibold text-slate-700">
            PDF/A Conformance Level
          </label>
          <select
            id="r45-conformance"
            value={conformanceLevel}
            onChange={(e) => setConformanceLevel(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {CONFORMANCE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r45-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r45-status"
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

        <div className="flex flex-wrap items-center gap-5">
          <label htmlFor="r45-embed-icc" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r45-embed-icc"
              type="checkbox"
              checked={embedIccProfile}
              onChange={(e) => setEmbedIccProfile(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Embed ICC Profile
          </label>
          <label htmlFor="r45-auto-fix" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r45-auto-fix"
              type="checkbox"
              checked={autoFixMinorIssues}
              onChange={(e) => setAutoFixMinorIssues(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Auto-fix Minor Issues
          </label>
          <label htmlFor="r45-strict" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r45-strict"
              type="checkbox"
              checked={strictValidation}
              onChange={(e) => setStrictValidation(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Strict VeraPDF Validation
          </label>
        </div>

        <div className="flex items-end justify-end md:col-span-2">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create PDF/A Profile'}
          </button>
        </div>
      </form>

      <div aria-label="VeraPDF PDF/A profiles list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading VeraPDF PDF/A profiles...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No VeraPDF PDF/A profiles configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Profile Name</th>
                  <th scope="col" className="px-4 py-3">Conformance</th>
                  <th scope="col" className="px-4 py-3">Options</th>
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
                            <label htmlFor={`r45-edit-conf-${item.id}`} className="sr-only">
                              Conformance level
                            </label>
                            <select
                              id={`r45-edit-conf-${item.id}`}
                              value={editConformance}
                              onChange={(e) => setEditConformance(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {CONFORMANCE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.conformanceLevel}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">
                        {item.embedIccProfile ? 'ICC' : 'No ICC'}
                        {' · '}
                        {item.autoFixMinorIssues ? 'Auto-fix' : 'Manual'}
                        {' · '}
                        {item.strictValidation ? 'Strict' : 'Lenient'}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r45-edit-status-${item.id}`} className="sr-only">
                              PDF/A profile status
                            </label>
                            <select
                              id={`r45-edit-status-${item.id}`}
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
