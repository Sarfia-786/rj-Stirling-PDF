import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch13AuthConfig,
  Batch13UiState,
  R62_ENDPOINT,
  WcagTagTreeRecord,
  getUiStateBadgeClasses,
  isBatch13ApiError,
  wcagTagTreeApi,
} from './batch13Api';

interface R62WcagTagPanelProps {
  auth: Batch13AuthConfig;
}

const COMPLIANCE_PROFILE_OPTIONS = [
  'WCAG_2_2_AA',
  'WCAG_2_1_AAA',
  'PDF_UA_1',
  'PDF_UA_2',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R62WcagTagPanel({ auth }: R62WcagTagPanelProps) {
  const [items, setItems] = useState<WcagTagTreeRecord[]>([]);
  const [uiState, setUiState] = useState<Batch13UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [documentName, setDocumentName] = useState<string>('annual-report-2026.pdf');
  const [complianceProfile, setComplianceProfile] = useState<string>('WCAG_2_2_AA');
  const [tagNodeCount, setTagNodeCount] = useState<string>('120');
  const [autoAltTextEnabled, setAutoAltTextEnabled] = useState<boolean>(true);
  const [enforceReadingOrder, setEnforceReadingOrder] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editComplianceProfile, setEditComplianceProfile] = useState<string>('WCAG_2_2_AA');
  const [editTagNodeCount, setEditTagNodeCount] = useState<string>('120');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await wcagTagTreeApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'WCAG tag tree service responded in degraded mode; showing latest records.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch13ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load WCAG tag trees.',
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
    const parsedNodes = Number.parseInt(tagNodeCount, 10);

    if (!documentName.trim()) {
      setErrorMessage('Document name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedNodes) || parsedNodes < 1 || parsedNodes > 100000) {
      setErrorMessage('Tag node count must be an integer between 1 and 100000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await wcagTagTreeApi.create(auth, {
        documentName: documentName.trim(),
        complianceProfile,
        tagNodeCount: parsedNodes,
        autoAltTextEnabled,
        enforceReadingOrder,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created WCAG tag tree for "${documentName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create WCAG tag tree.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: WcagTagTreeRecord) => {
    setEditingId(item.id);
    setEditComplianceProfile(item.complianceProfile || 'WCAG_2_2_AA');
    setEditTagNodeCount(String(item.tagNodeCount ?? 120));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: WcagTagTreeRecord) => {
    const parsedNodes = Number.parseInt(editTagNodeCount, 10);
    if (!Number.isFinite(parsedNodes) || parsedNodes < 1 || parsedNodes > 100000) {
      setErrorMessage('Tag node count must be an integer between 1 and 100000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await wcagTagTreeApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        complianceProfile: editComplianceProfile,
        tagNodeCount: parsedNodes,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated WCAG tag tree "${item.documentName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update WCAG tag tree.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: WcagTagTreeRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await wcagTagTreeApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted WCAG tag tree "${item.documentName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete WCAG tag tree.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r62-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r62-heading" className="text-lg font-semibold text-slate-900">
            R43-F62 — Accessibility Tag Tree Editor (WCAG)
          </h2>
          <p className="font-mono text-xs text-slate-500">{R62_ENDPOINT}</p>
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
        aria-label="Create WCAG tag tree"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r62-document-name" className="block text-xs font-semibold text-slate-700">
            Document Name
          </label>
          <input
            id="r62-document-name"
            type="text"
            required
            value={documentName}
            onChange={(e) => setDocumentName(e.target.value)}
            placeholder="annual-report-2026.pdf"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r62-compliance-profile" className="block text-xs font-semibold text-slate-700">
            Compliance Profile
          </label>
          <select
            id="r62-compliance-profile"
            value={complianceProfile}
            onChange={(e) => setComplianceProfile(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {COMPLIANCE_PROFILE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r62-tag-node-count" className="block text-xs font-semibold text-slate-700">
            Tag Node Count (1–100000)
          </label>
          <input
            id="r62-tag-node-count"
            type="number"
            min={1}
            max={100000}
            required
            value={tagNodeCount}
            onChange={(e) => setTagNodeCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r62-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r62-status"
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
            <label htmlFor="r62-auto-alt" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r62-auto-alt"
                type="checkbox"
                checked={autoAltTextEnabled}
                onChange={(e) => setAutoAltTextEnabled(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Auto-Generate Alt Text
            </label>

            <label htmlFor="r62-reading-order" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r62-reading-order"
                type="checkbox"
                checked={enforceReadingOrder}
                onChange={(e) => setEnforceReadingOrder(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Enforce Logical Reading Order
            </label>
          </div>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Tag Tree'}
          </button>
        </div>
      </form>

      <div aria-label="WCAG tag trees list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading WCAG tag trees...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No WCAG tag trees configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Document Name</th>
                  <th scope="col" className="px-4 py-3">Compliance Profile</th>
                  <th scope="col" className="px-4 py-3">Tag Nodes</th>
                  <th scope="col" className="px-4 py-3">Checks</th>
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
                        <div>{item.documentName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r62-edit-profile-${item.id}`} className="sr-only">
                              Compliance profile
                            </label>
                            <select
                              id={`r62-edit-profile-${item.id}`}
                              value={editComplianceProfile}
                              onChange={(e) => setEditComplianceProfile(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {COMPLIANCE_PROFILE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.complianceProfile}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r62-edit-nodes-${item.id}`} className="sr-only">
                              Tag node count
                            </label>
                            <input
                              id={`r62-edit-nodes-${item.id}`}
                              type="number"
                              min={1}
                              max={100000}
                              value={editTagNodeCount}
                              onChange={(e) => setEditTagNodeCount(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.tagNodeCount}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.autoAltTextEnabled ? 'auto-alt' : 'manual-alt'}
                        {item.enforceReadingOrder ? ' · reading-order' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r62-edit-status-${item.id}`} className="sr-only">
                              Tag tree status
                            </label>
                            <select
                              id={`r62-edit-status-${item.id}`}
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
