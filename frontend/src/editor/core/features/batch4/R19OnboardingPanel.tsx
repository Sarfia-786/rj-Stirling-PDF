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

export interface OnboardingImportRecord {
  id: string;
  templateKey: string;
  sourceFormat: string;
  importedItemCount: number;
  steps: string[];
  currentStage?: string;
  note?: string;
  version?: number;
}

interface R19OnboardingPanelProps {
  auth: Batch4AuthConfig;
}

export default function R19OnboardingPanel({ auth }: R19OnboardingPanelProps) {
  const [items, setItems] = useState<OnboardingImportRecord[]>([]);
  const [uiState, setUiState] = useState<Batch4UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading onboarding workflows...');
  const [apiError, setApiError] = useState<Batch4ApiError | null>(null);
  const [busy, setBusy] = useState<boolean>(false);

  // Create form state
  const [templateKey, setTemplateKey] = useState<string>('enterprise-pdf-migration');
  const [sourceFormat, setSourceFormat] = useState<string>('ACROBAT_BUNDLE');
  const [importedItemCount, setImportedItemCount] = useState<string>('25');
  const [stepsInput, setStepsInput] = useState<string>('upload,validate,map-fields,publish');

  // Stage transition (PATCH) state
  const [stageId, setStageId] = useState<string | null>(null);
  const [stageVersion, setStageVersion] = useState<string>('1');
  const [nextStage, setNextStage] = useState<string>('VALIDATED');
  const [stageNote, setStageNote] = useState<string>('Schema and templates validated');

  const loadWorkflows = useCallback(
    async (preserveSuccessMessage?: string) => {
      setBusy(true);
      setUiState('loading');
      setApiError(null);
      try {
        const res = await batch4Fetch<unknown>(BATCH4_ENDPOINTS.r19Onboarding, auth, {
          method: 'GET',
        });
        const list = extractList<OnboardingImportRecord>(res.data);
        setItems(list);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Importer service running in degraded mode. Template previews may lag.');
        } else if (preserveSuccessMessage) {
          setUiState('success');
          setStatusMessage(preserveSuccessMessage);
        } else if (list.length === 0) {
          setUiState('empty');
          setStatusMessage('No onboarding import jobs found.');
        } else {
          setUiState('active');
          setStatusMessage(`Loaded ${list.length} onboarding workflow${list.length === 1 ? '' : 's'}.`);
        }
      } catch (err) {
        if (isBatch4ApiError(err)) {
          setApiError(err);
          setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
          setStatusMessage(err.message);
        } else {
          setUiState('error');
          setStatusMessage('Failed to load onboarding workflows.');
        }
      } finally {
        setBusy(false);
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadWorkflows();
  }, [loadWorkflows]);

  const handleCreate = async (e: FormEvent) => {
    e.preventDefault();
    if (!templateKey.trim()) {
      setUiState('error');
      setStatusMessage('Template key is required.');
      return;
    }
    setBusy(true);
    setApiError(null);
    const steps = stepsInput
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);

    try {
      await batch4Fetch<OnboardingImportRecord>(BATCH4_ENDPOINTS.r19Onboarding, auth, {
        method: 'POST',
        body: {
          templateKey: templateKey.trim(),
          sourceFormat: sourceFormat.trim(),
          importedItemCount: Math.max(0, Number.parseInt(importedItemCount, 10) || 0),
          steps,
        },
      });
      await loadWorkflows(`Created import workflow for template "${templateKey.trim()}".`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to create onboarding workflow.');
      }
      setBusy(false);
    }
  };

  const openStageForm = (record: OnboardingImportRecord) => {
    setStageId(record.id);
    setStageVersion(String(record.version ?? 1));
    setNextStage('COMPLETED');
    setStageNote('Advanced via Batch 4 console');
  };

  const handleStageAdvance = async (e: FormEvent) => {
    e.preventDefault();
    if (!stageId) return;
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<OnboardingImportRecord>(
        `${BATCH4_ENDPOINTS.r19Onboarding}/${encodeURIComponent(stageId)}/stage`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: Number.parseInt(stageVersion, 10) || 1,
            nextStage: nextStage.trim(),
            note: stageNote.trim(),
          },
        },
      );
      const advancedId = stageId;
      setStageId(null);
      await loadWorkflows(`Advanced workflow ${advancedId} to ${nextStage.trim()}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to advance workflow stage.');
      }
      setBusy(false);
    }
  };

  const handleDelete = async (id: string) => {
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<void>(`${BATCH4_ENDPOINTS.r19Onboarding}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      if (stageId === id) {
        setStageId(null);
      }
      await loadWorkflows(`Deleted onboarding workflow ${id}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to delete onboarding workflow.');
      }
      setBusy(false);
    }
  };

  return (
    <section
      aria-labelledby="r19-heading"
      aria-busy={busy}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r19-heading" className="text-lg font-semibold text-slate-900">
            R43-F19: Zero-Friction Importer &amp; Interactive Templates
          </h2>
          <p className="text-sm text-slate-600">
            Launch guided template imports, track step pipelines, and advance onboarding stages.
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
            onClick={() => void loadWorkflows()}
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
        aria-label="Create onboarding import workflow"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-4"
      >
        <div>
          <label htmlFor="r19-template-key" className="block text-xs font-medium text-slate-700">
            Template Key
          </label>
          <input
            id="r19-template-key"
            type="text"
            required
            value={templateKey}
            onChange={(e) => setTemplateKey(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r19-source-format" className="block text-xs font-medium text-slate-700">
            Source Format
          </label>
          <select
            id="r19-source-format"
            value={sourceFormat}
            onChange={(e) => setSourceFormat(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          >
            <option value="ACROBAT_BUNDLE">ACROBAT_BUNDLE</option>
            <option value="DOCUSIGN_ZIP">DOCUSIGN_ZIP</option>
            <option value="CSV_MANIFEST">CSV_MANIFEST</option>
            <option value="JSON_WORKSPACE">JSON_WORKSPACE</option>
          </select>
        </div>

        <div>
          <label htmlFor="r19-item-count" className="block text-xs font-medium text-slate-700">
            Imported Item Count
          </label>
          <input
            id="r19-item-count"
            type="number"
            min={0}
            required
            value={importedItemCount}
            onChange={(e) => setImportedItemCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div className="flex items-end gap-2">
          <div className="flex-1">
            <label htmlFor="r19-steps" className="block text-xs font-medium text-slate-700">
              Steps (comma-separated)
            </label>
            <input
              id="r19-steps"
              type="text"
              value={stepsInput}
              onChange={(e) => setStepsInput(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-xs text-slate-900"
            />
          </div>
          <button
            type="submit"
            disabled={busy}
            className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            Start Import
          </button>
        </div>
      </form>

      {stageId && (
        <form
          onSubmit={handleStageAdvance}
          aria-label="Advance onboarding stage"
          className="grid grid-cols-1 gap-3 rounded-lg border border-indigo-200 bg-indigo-50 p-4 md:grid-cols-4"
        >
          <div>
            <label htmlFor="r19-next-stage" className="block text-xs font-medium text-indigo-900">
              Next Stage ({stageId})
            </label>
            <select
              id="r19-next-stage"
              value={nextStage}
              onChange={(e) => setNextStage(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            >
              <option value="UPLOADED">UPLOADED</option>
              <option value="VALIDATED">VALIDATED</option>
              <option value="MAPPED">MAPPED</option>
              <option value="COMPLETED">COMPLETED</option>
            </select>
          </div>

          <div>
            <label htmlFor="r19-stage-note" className="block text-xs font-medium text-indigo-900">
              Transition Note
            </label>
            <input
              id="r19-stage-note"
              type="text"
              required
              value={stageNote}
              onChange={(e) => setStageNote(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r19-stage-ver" className="block text-xs font-medium text-indigo-900">
              Expected Version
            </label>
            <input
              id="r19-stage-ver"
              type="number"
              min={1}
              required
              value={stageVersion}
              onChange={(e) => setStageVersion(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div className="flex items-end gap-2">
            <button
              type="submit"
              disabled={busy}
              className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
            >
              Advance Stage
            </button>
            <button
              type="button"
              onClick={() => setStageId(null)}
              className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-700 hover:bg-slate-50"
            >
              Cancel
            </button>
          </div>
        </form>
      )}

      {uiState === 'loading' && items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading onboarding import jobs...
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No onboarding imports yet. Start a zero-friction template import above.
        </div>
      ) : (
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Template Key</th>
                <th scope="col" className="px-3 py-2">Source / Count</th>
                <th scope="col" className="px-3 py-2">Steps</th>
                <th scope="col" className="px-3 py-2">Stage / Ver</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {items.map((item) => (
                <tr key={item.id}>
                  <td className="px-3 py-2 font-medium text-slate-900">
                    {item.templateKey}
                    <div className="text-xs font-normal text-slate-500">{item.id}</div>
                  </td>
                  <td className="px-3 py-2 text-slate-700">
                    {item.sourceFormat} · {item.importedItemCount} items
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-600">
                    {Array.isArray(item.steps) ? item.steps.join(' -> ') : String(item.steps ?? '')}
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-700">
                    <span className="font-medium">{item.currentStage ?? 'INITIATED'}</span> (v{item.version ?? 1})
                    {item.note && <div className="text-slate-500">{item.note}</div>}
                  </td>
                  <td className="px-3 py-2 text-right">
                    <div className="inline-flex gap-2">
                      <button
                        type="button"
                        onClick={() => openStageForm(item)}
                        disabled={busy}
                        className="rounded border border-indigo-200 bg-indigo-50 px-2 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100 disabled:opacity-50"
                      >
                        Advance Stage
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
