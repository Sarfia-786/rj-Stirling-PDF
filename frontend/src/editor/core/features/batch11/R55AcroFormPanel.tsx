import React, { useCallback, useEffect, useState } from 'react';
import {
  AcroFormRecord,
  Batch11AuthConfig,
  Batch11UiState,
  R55_ENDPOINT,
  acroFormApi,
  getUiStateBadgeClasses,
  isBatch11ApiError,
} from './batch11Api';

interface R55AcroFormPanelProps {
  auth: Batch11AuthConfig;
}

const SCHEMA_MODE_OPTIONS = ['INTERACTIVE_JSON', 'XFA_COMPAT', 'SIGNATURE_ONLY', 'READONLY_TEMPLATE'];
const STATUS_OPTIONS = ['DRAFT', 'ACTIVE', 'FLATTENED', 'DEGRADED', 'ARCHIVED'];

export default function R55AcroFormPanel({ auth }: R55AcroFormPanelProps) {
  const [items, setItems] = useState<AcroFormRecord[]>([]);
  const [uiState, setUiState] = useState<Batch11UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [formName, setFormName] = useState<string>('vendor-onboarding-w9');
  const [fieldSchemaMode, setFieldSchemaMode] = useState<string>('INTERACTIVE_JSON');
  const [fieldCount, setFieldCount] = useState<string>('18');
  const [flattenOnExport, setFlattenOnExport] = useState<boolean>(true);
  const [needAppearances, setNeedAppearances] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editFieldCount, setEditFieldCount] = useState<string>('18');
  const [editFlattenOnExport, setEditFlattenOnExport] = useState<boolean>(true);
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await acroFormApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'AcroForm builder service responded in degraded mode; showing latest forms.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch11ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load AcroForm templates.',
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
    const parsedFieldCount = Number.parseInt(fieldCount, 10);

    if (!formName.trim()) {
      setErrorMessage('Form name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedFieldCount) || parsedFieldCount < 1 || parsedFieldCount > 1000) {
      setErrorMessage('Field count must be an integer between 1 and 1000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await acroFormApi.create(auth, {
        formName: formName.trim(),
        fieldSchemaMode,
        fieldCount: parsedFieldCount,
        flattenOnExport,
        needAppearances,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created AcroForm template "${formName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create AcroForm template.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AcroFormRecord) => {
    setEditingId(item.id);
    setEditFieldCount(String(item.fieldCount ?? 1));
    setEditFlattenOnExport(Boolean(item.flattenOnExport));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: AcroFormRecord) => {
    const parsedFieldCount = Number.parseInt(editFieldCount, 10);
    if (!Number.isFinite(parsedFieldCount) || parsedFieldCount < 1 || parsedFieldCount > 1000) {
      setErrorMessage('Field count must be an integer between 1 and 1000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await acroFormApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        fieldCount: parsedFieldCount,
        flattenOnExport: editFlattenOnExport,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated AcroForm template "${item.formName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update AcroForm template.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: AcroFormRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await acroFormApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted AcroForm template "${item.formName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch11ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete AcroForm template.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r55-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r55-heading" className="text-lg font-semibold text-slate-900">
            R43-F55 — Interactive AcroForm Builder &amp; Flatten
          </h2>
          <p className="font-mono text-xs text-slate-500">{R55_ENDPOINT}</p>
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
        aria-label="Create AcroForm template"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r55-form-name" className="block text-xs font-semibold text-slate-700">
            Form Name
          </label>
          <input
            id="r55-form-name"
            type="text"
            required
            value={formName}
            onChange={(e) => setFormName(e.target.value)}
            placeholder="vendor-onboarding-w9"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r55-schema-mode" className="block text-xs font-semibold text-slate-700">
            Field Schema Mode
          </label>
          <select
            id="r55-schema-mode"
            value={fieldSchemaMode}
            onChange={(e) => setFieldSchemaMode(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {SCHEMA_MODE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r55-field-count" className="block text-xs font-semibold text-slate-700">
            Field Count (1–1000)
          </label>
          <input
            id="r55-field-count"
            type="number"
            min={1}
            max={1000}
            required
            value={fieldCount}
            onChange={(e) => setFieldCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r55-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r55-status"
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

        <div className="flex flex-wrap items-center gap-4">
          <label htmlFor="r55-flatten" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r55-flatten"
              type="checkbox"
              checked={flattenOnExport}
              onChange={(e) => setFlattenOnExport(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Flatten On Export
          </label>
          <label htmlFor="r55-appearances" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
            <input
              id="r55-appearances"
              type="checkbox"
              checked={needAppearances}
              onChange={(e) => setNeedAppearances(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
            />
            Need Appearances
          </label>
        </div>

        <div className="flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create AcroForm'}
          </button>
        </div>
      </form>

      <div aria-label="AcroForm templates list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading AcroForm templates...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No AcroForm templates configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Form Name</th>
                  <th scope="col" className="px-4 py-3">Schema Mode</th>
                  <th scope="col" className="px-4 py-3">Fields</th>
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
                        <div>{item.formName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-800">
                        {item.fieldSchemaMode}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r55-edit-count-${item.id}`} className="sr-only">
                              Field count
                            </label>
                            <input
                              id={`r55-edit-count-${item.id}`}
                              type="number"
                              min={1}
                              max={1000}
                              value={editFieldCount}
                              onChange={(e) => setEditFieldCount(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">{item.fieldCount}</span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <label htmlFor={`r55-edit-flatten-${item.id}`} className="inline-flex items-center gap-1.5 text-xs text-slate-700">
                            <input
                              id={`r55-edit-flatten-${item.id}`}
                              type="checkbox"
                              checked={editFlattenOnExport}
                              onChange={(e) => setEditFlattenOnExport(e.target.checked)}
                              className="h-3.5 w-3.5 rounded border-slate-300 text-indigo-600"
                            />
                            Flatten
                          </label>
                        ) : (
                          <span className="font-mono text-xs text-slate-700">
                            {item.flattenOnExport ? 'flatten' : 'editable'}
                            {item.needAppearances ? ' · appear' : ''}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r55-edit-status-${item.id}`} className="sr-only">
                              Form status
                            </label>
                            <select
                              id={`r55-edit-status-${item.id}`}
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
