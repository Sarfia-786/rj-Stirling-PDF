import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch13AuthConfig,
  Batch13UiState,
  ClosingBinderRecord,
  R63_ENDPOINT,
  closingBinderApi,
  getUiStateBadgeClasses,
  isBatch13ApiError,
} from './batch13Api';

interface R63BinderPanelProps {
  auth: Batch13AuthConfig;
}

const ASSEMBLY_MODE_OPTIONS = [
  'CLOSING_BINDER_INDEXED',
  'PDF_PORTFOLIO_PACKAGE',
  'TABBED_SECTION_MERGE',
  'FLAT_CONCATENATION',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R63BinderPanel({ auth }: R63BinderPanelProps) {
  const [items, setItems] = useState<ClosingBinderRecord[]>([]);
  const [uiState, setUiState] = useState<Batch13UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [binderName, setBinderName] = useState<string>('series-c-closing-binder');
  const [assemblyMode, setAssemblyMode] = useState<string>('CLOSING_BINDER_INDEXED');
  const [documentCount, setDocumentCount] = useState<string>('42');
  const [generateIndexToc, setGenerateIndexToc] = useState<boolean>(true);
  const [includeCoverTabs, setIncludeCoverTabs] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editAssemblyMode, setEditAssemblyMode] = useState<string>('CLOSING_BINDER_INDEXED');
  const [editDocumentCount, setEditDocumentCount] = useState<string>('42');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await closingBinderApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Closing-binder service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load closing binders.',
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
    const parsedDocs = Number.parseInt(documentCount, 10);

    if (!binderName.trim()) {
      setErrorMessage('Binder name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedDocs) || parsedDocs < 1 || parsedDocs > 5000) {
      setErrorMessage('Document count must be an integer between 1 and 5000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await closingBinderApi.create(auth, {
        binderName: binderName.trim(),
        assemblyMode,
        documentCount: parsedDocs,
        generateIndexToc,
        includeCoverTabs,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created closing binder "${binderName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create closing binder.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: ClosingBinderRecord) => {
    setEditingId(item.id);
    setEditAssemblyMode(item.assemblyMode || 'CLOSING_BINDER_INDEXED');
    setEditDocumentCount(String(item.documentCount ?? 42));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: ClosingBinderRecord) => {
    const parsedDocs = Number.parseInt(editDocumentCount, 10);
    if (!Number.isFinite(parsedDocs) || parsedDocs < 1 || parsedDocs > 5000) {
      setErrorMessage('Document count must be an integer between 1 and 5000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await closingBinderApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        assemblyMode: editAssemblyMode,
        documentCount: parsedDocs,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated closing binder "${item.binderName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update closing binder.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: ClosingBinderRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await closingBinderApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted closing binder "${item.binderName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete closing binder.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r63-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r63-heading" className="text-lg font-semibold text-slate-900">
            R43-F63 — Portfolio &amp; Closing-Binder Assembler
          </h2>
          <p className="font-mono text-xs text-slate-500">{R63_ENDPOINT}</p>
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
        aria-label="Create closing binder"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r63-binder-name" className="block text-xs font-semibold text-slate-700">
            Binder Name
          </label>
          <input
            id="r63-binder-name"
            type="text"
            required
            value={binderName}
            onChange={(e) => setBinderName(e.target.value)}
            placeholder="series-c-closing-binder"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r63-assembly-mode" className="block text-xs font-semibold text-slate-700">
            Assembly Mode
          </label>
          <select
            id="r63-assembly-mode"
            value={assemblyMode}
            onChange={(e) => setAssemblyMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {ASSEMBLY_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r63-document-count" className="block text-xs font-semibold text-slate-700">
            Document Count (1–5000)
          </label>
          <input
            id="r63-document-count"
            type="number"
            min={1}
            max={5000}
            required
            value={documentCount}
            onChange={(e) => setDocumentCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r63-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r63-status"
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
            <label htmlFor="r63-index-toc" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r63-index-toc"
                type="checkbox"
                checked={generateIndexToc}
                onChange={(e) => setGenerateIndexToc(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Generate Indexed TOC
            </label>

            <label htmlFor="r63-cover-tabs" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r63-cover-tabs"
                type="checkbox"
                checked={includeCoverTabs}
                onChange={(e) => setIncludeCoverTabs(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Include Section Cover Tabs
            </label>
          </div>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Binder'}
          </button>
        </div>
      </form>

      <div aria-label="Closing binders list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading closing binders...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No closing binders configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Binder Name</th>
                  <th scope="col" className="px-4 py-3">Assembly Mode</th>
                  <th scope="col" className="px-4 py-3">Documents</th>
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
                        <div>{item.binderName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r63-edit-mode-${item.id}`} className="sr-only">
                              Assembly mode
                            </label>
                            <select
                              id={`r63-edit-mode-${item.id}`}
                              value={editAssemblyMode}
                              onChange={(e) => setEditAssemblyMode(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {ASSEMBLY_MODE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.assemblyMode}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r63-edit-docs-${item.id}`} className="sr-only">
                              Document count
                            </label>
                            <input
                              id={`r63-edit-docs-${item.id}`}
                              type="number"
                              min={1}
                              max={5000}
                              value={editDocumentCount}
                              onChange={(e) => setEditDocumentCount(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.documentCount}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.generateIndexToc ? 'TOC' : 'no-TOC'}
                        {item.includeCoverTabs ? ' · tabs' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r63-edit-status-${item.id}`} className="sr-only">
                              Binder status
                            </label>
                            <select
                              id={`r63-edit-status-${item.id}`}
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
