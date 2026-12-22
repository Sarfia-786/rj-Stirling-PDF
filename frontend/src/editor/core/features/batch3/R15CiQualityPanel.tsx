import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch3Fetch,
  extractListItems,
  formatErrorMessage,
  safeJsonParse,
  uiStateBadgeClasses,
  type Batch3AuthConfig,
  type PanelUiState,
} from './batch3Api';

const BASE_PATH = '/api/v2/rj_stirling_pdf/automated-contract-load-regression-ci-suite';

export interface CiStageDefinition {
  name: string;
  dependsOn?: string[];
  status?: string;
}

export interface CiQualityRunRecord {
  id: string;
  version?: number;
  suiteName: string;
  commitSha: string;
  p95LatencyMs: number;
  p99LatencyMs: number;
  p95BudgetMs: number;
  p99BudgetMs: number;
  passedTests: number;
  failedTests: number;
  skippedTests: number;
  stages?: Array<CiStageDefinition | string>;
  gateStatus?: string;
  status?: string;
}

interface R15CiQualityPanelProps {
  auth: Batch3AuthConfig;
}

const DEFAULT_STAGES_JSON = JSON.stringify(
  [
    { name: 'contract-tests', dependsOn: [], status: 'PASSED' },
    { name: 'load-benchmark', dependsOn: ['contract-tests'], status: 'PASSED' },
    { name: 'regression-gate', dependsOn: ['load-benchmark'], status: 'PASSED' },
  ],
  null,
  2,
);

export default function R15CiQualityPanel({ auth }: R15CiQualityPanelProps) {
  const [runs, setRuns] = useState<CiQualityRunRecord[]>([]);
  const [uiState, setUiState] = useState<PanelUiState>('loading');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [suiteName, setSuiteName] = useState('batch3-release-gate');
  const [commitSha, setCommitSha] = useState('a1b2c3d4e5f6');
  const [p95LatencyMs, setP95LatencyMs] = useState('180');
  const [p99LatencyMs, setP99LatencyMs] = useState('340');
  const [p95BudgetMs, setP95BudgetMs] = useState('250');
  const [p99BudgetMs, setP99BudgetMs] = useState('500');
  const [passedTests, setPassedTests] = useState('128');
  const [failedTests, setFailedTests] = useState('0');
  const [skippedTests, setSkippedTests] = useState('2');
  const [stagesJson, setStagesJson] = useState(DEFAULT_STAGES_JSON);

  // Edit form state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editP95LatencyMs, setEditP95LatencyMs] = useState('');
  const [editP99LatencyMs, setEditP99LatencyMs] = useState('');
  const [editPassedTests, setEditPassedTests] = useState('');
  const [editFailedTests, setEditFailedTests] = useState('');
  const [editSkippedTests, setEditSkippedTests] = useState('');

  const isRunBreached = useCallback((run: CiQualityRunRecord): boolean => {
    const gate = (run.gateStatus ?? run.status ?? '').toUpperCase();
    return (
      run.failedTests > 0 ||
      run.p95LatencyMs > run.p95BudgetMs ||
      run.p99LatencyMs > run.p99BudgetMs ||
      gate === 'FAILED' ||
      gate === 'BLOCKED' ||
      gate === 'DEGRADED'
    );
  }, []);

  const computeListState = useCallback(
    (items: CiQualityRunRecord[], wasMutation = false): PanelUiState => {
      if (items.length === 0) {
        return 'empty';
      }
      if (items.some(isRunBreached)) {
        return 'degraded';
      }
      return wasMutation ? 'success' : 'active';
    },
    [isRunBreached],
  );

  const fetchRuns = useCallback(
    async (afterMutation = false) => {
      setUiState('loading');
      setErrorMessage(null);
      try {
        const raw = await batch3Fetch<unknown>(BASE_PATH, auth, { method: 'GET' });
        const list = extractListItems<CiQualityRunRecord>(raw);
        setRuns(list);
        setUiState(computeListState(list, afterMutation));
      } catch (err) {
        setErrorMessage(formatErrorMessage(err));
        setUiState('error');
      }
    },
    [auth, computeListState],
  );

  useEffect(() => {
    void fetchRuns(false);
  }, [fetchRuns]);

  const handleCreate = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setErrorMessage(null);
    setStatusMessage(null);

    const parsedStages = safeJsonParse<Array<CiStageDefinition | string>>(stagesJson, []);
    if (!parsedStages.ok || !Array.isArray(parsedStages.value)) {
      setErrorMessage(
        `Invalid stages JSON array: ${parsedStages.ok ? 'Expected JSON array.' : parsedStages.error}`,
      );
      setUiState('error');
      return;
    }

    setSubmitting(true);
    try {
      await batch3Fetch<CiQualityRunRecord>(BASE_PATH, auth, {
        method: 'POST',
        body: {
          suiteName: suiteName.trim(),
          commitSha: commitSha.trim(),
          p95LatencyMs: Number(p95LatencyMs),
          p99LatencyMs: Number(p99LatencyMs),
          p95BudgetMs: Number(p95BudgetMs),
          p99BudgetMs: Number(p99BudgetMs),
          passedTests: Number(passedTests),
          failedTests: Number(failedTests),
          skippedTests: Number(skippedTests),
          stages: parsedStages.value,
        },
      });
      setStatusMessage(`Recorded CI suite run "${suiteName.trim()}" (${commitSha.trim()}).`);
      await fetchRuns(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const beginEdit = (run: CiQualityRunRecord) => {
    setEditingId(run.id);
    setEditP95LatencyMs(String(run.p95LatencyMs));
    setEditP99LatencyMs(String(run.p99LatencyMs));
    setEditPassedTests(String(run.passedTests));
    setEditFailedTests(String(run.failedTests));
    setEditSkippedTests(String(run.skippedTests));
    setErrorMessage(null);
  };

  const handleUpdate = async (run: CiQualityRunRecord) => {
    setBusyId(run.id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<CiQualityRunRecord>(`${BASE_PATH}/${encodeURIComponent(run.id)}`, auth, {
        method: 'PATCH',
        body: {
          expectedVersion: run.version ?? 1,
          p95LatencyMs: Number(editP95LatencyMs),
          p99LatencyMs: Number(editP99LatencyMs),
          passedTests: Number(editPassedTests),
          failedTests: Number(editFailedTests),
          skippedTests: Number(editSkippedTests),
        },
      });
      setEditingId(null);
      setStatusMessage(`Updated CI suite run ${run.id}.`);
      await fetchRuns(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<void>(`${BASE_PATH}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setStatusMessage(`Deleted CI suite run ${id}.`);
      await fetchRuns(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      role="region"
      aria-labelledby="r15-ci-quality-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r15-ci-quality-heading" className="text-lg font-semibold text-slate-900">
            R43-F15 · Automated Contract, Load &amp; Regression CI Suite
          </h2>
          <p className="text-sm text-slate-600">
            Track DAG pipeline stages, enforce P95/P99 latency budgets, and audit test regression gates.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold uppercase tracking-wide ${uiStateBadgeClasses(uiState)}`}
          >
            State: {uiState}
          </span>
          <button
            type="button"
            onClick={() => void fetchRuns(false)}
            disabled={uiState === 'loading'}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </div>

      {errorMessage && (
        <div role="alert" className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800">
          {errorMessage}
        </div>
      )}

      {statusMessage && !errorMessage && (
        <div
          aria-live="polite"
          className="rounded-lg border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800"
        >
          {statusMessage}
        </div>
      )}

      {uiState === 'degraded' && (
        <div role="alert" className="rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-sm text-amber-900">
          CI quality gate breach: one or more runs reported test failures or exceeded P95/P99 latency budgets.
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Create CI quality suite run"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r15-suite-name" className="block text-xs font-medium text-slate-700">
            Suite Name
          </label>
          <input
            id="r15-suite-name"
            type="text"
            required
            value={suiteName}
            onChange={(e) => setSuiteName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r15-commit-sha" className="block text-xs font-medium text-slate-700">
            Commit SHA
          </label>
          <input
            id="r15-commit-sha"
            type="text"
            required
            value={commitSha}
            onChange={(e) => setCommitSha(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-sm text-slate-900"
          />
        </div>
        <div className="grid grid-cols-2 gap-2">
          <div>
            <label htmlFor="r15-p95" className="block text-xs font-medium text-slate-700">
              P95 (ms)
            </label>
            <input
              id="r15-p95"
              type="number"
              min="0"
              required
              value={p95LatencyMs}
              onChange={(e) => setP95LatencyMs(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
          <div>
            <label htmlFor="r15-p95-budget" className="block text-xs font-medium text-slate-700">
              P95 Budget
            </label>
            <input
              id="r15-p95-budget"
              type="number"
              min="1"
              required
              value={p95BudgetMs}
              onChange={(e) => setP95BudgetMs(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
        </div>
        <div className="grid grid-cols-2 gap-2">
          <div>
            <label htmlFor="r15-p99" className="block text-xs font-medium text-slate-700">
              P99 (ms)
            </label>
            <input
              id="r15-p99"
              type="number"
              min="0"
              required
              value={p99LatencyMs}
              onChange={(e) => setP99LatencyMs(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
          <div>
            <label htmlFor="r15-p99-budget" className="block text-xs font-medium text-slate-700">
              P99 Budget
            </label>
            <input
              id="r15-p99-budget"
              type="number"
              min="1"
              required
              value={p99BudgetMs}
              onChange={(e) => setP99BudgetMs(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
        </div>
        <div className="grid grid-cols-3 gap-2 md:col-span-2">
          <div>
            <label htmlFor="r15-passed" className="block text-xs font-medium text-slate-700">
              Passed
            </label>
            <input
              id="r15-passed"
              type="number"
              min="0"
              required
              value={passedTests}
              onChange={(e) => setPassedTests(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
          <div>
            <label htmlFor="r15-failed" className="block text-xs font-medium text-slate-700">
              Failed
            </label>
            <input
              id="r15-failed"
              type="number"
              min="0"
              required
              value={failedTests}
              onChange={(e) => setFailedTests(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
          <div>
            <label htmlFor="r15-skipped" className="block text-xs font-medium text-slate-700">
              Skipped
            </label>
            <input
              id="r15-skipped"
              type="number"
              min="0"
              required
              value={skippedTests}
              onChange={(e) => setSkippedTests(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm"
            />
          </div>
        </div>
        <div className="md:col-span-3">
          <label htmlFor="r15-stages" className="block text-xs font-medium text-slate-700">
            DAG Stages (JSON array)
          </label>
          <textarea
            id="r15-stages"
            rows={3}
            value={stagesJson}
            onChange={(e) => setStagesJson(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>
        <div className="md:col-span-3 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Recording...' : 'Create CI Suite Run'}
          </button>
        </div>
      </form>

      <div aria-live="polite" className="space-y-3">
        {uiState === 'loading' && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 p-4 text-sm text-blue-700">
            Loading CI suite runs...
          </p>
        )}

        {uiState === 'empty' && (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            No CI contract/load/regression runs recorded yet.
          </p>
        )}

        {runs.length > 0 && (
          <div className="space-y-3">
            {runs.map((run) => {
              const breached = isRunBreached(run);
              const isEditing = editingId === run.id;
              return (
                <article
                  key={run.id}
                  className={`rounded-lg border p-4 ${
                    breached ? 'border-amber-300 bg-amber-50/40' : 'border-slate-200 bg-white'
                  }`}
                >
                  <div className="flex flex-wrap items-start justify-between gap-3">
                    <div>
                      <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-sm font-semibold text-slate-900">{run.suiteName}</h3>
                        <span className="rounded bg-slate-100 px-2 py-0.5 font-mono text-xs text-slate-700">
                          {run.commitSha}
                        </span>
                        <span
                          className={`rounded px-2 py-0.5 text-xs font-semibold ${
                            breached
                              ? 'bg-red-100 text-red-800'
                              : 'bg-emerald-100 text-emerald-800'
                          }`}
                        >
                          {run.gateStatus ?? run.status ?? (breached ? 'GATE_FAILED' : 'GATE_PASSED')}
                        </span>
                        <span className="text-xs text-slate-500">v{run.version ?? 1}</span>
                      </div>
                      <p className="mt-1 text-xs text-slate-600">
                        P95: {run.p95LatencyMs}ms / {run.p95BudgetMs}ms · P99: {run.p99LatencyMs}ms /{' '}
                        {run.p99BudgetMs}ms · Tests: {run.passedTests} passed, {run.failedTests} failed,{' '}
                        {run.skippedTests} skipped
                      </p>
                      {run.stages && run.stages.length > 0 && (
                        <div className="mt-2 flex flex-wrap gap-1.5">
                          {run.stages.map((stage, idx) => {
                            const label =
                              typeof stage === 'string'
                                ? stage
                                : `${stage.name}${stage.status ? ` (${stage.status})` : ''}`;
                            return (
                              <span
                                key={`${run.id}-stage-${idx}`}
                                className="rounded-full border border-slate-200 bg-white px-2.5 py-0.5 text-xs text-slate-700"
                              >
                                {label}
                              </span>
                            );
                          })}
                        </div>
                      )}
                    </div>

                    <div className="flex items-center gap-2">
                      <button
                        type="button"
                        onClick={() => (isEditing ? setEditingId(null) : beginEdit(run))}
                        className="rounded border border-slate-300 bg-white px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                      >
                        {isEditing ? 'Cancel' : 'Update'}
                      </button>
                      <button
                        type="button"
                        disabled={busyId === run.id}
                        onClick={() => void handleDelete(run.id)}
                        className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                      >
                        Delete
                      </button>
                    </div>
                  </div>

                  {isEditing && (
                    <div className="mt-4 grid grid-cols-2 gap-3 border-t border-slate-200 pt-3 sm:grid-cols-6">
                      <div>
                        <label
                          htmlFor={`r15-edit-p95-${run.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          P95 (ms)
                        </label>
                        <input
                          id={`r15-edit-p95-${run.id}`}
                          type="number"
                          min="0"
                          value={editP95LatencyMs}
                          onChange={(e) => setEditP95LatencyMs(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      </div>
                      <div>
                        <label
                          htmlFor={`r15-edit-p99-${run.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          P99 (ms)
                        </label>
                        <input
                          id={`r15-edit-p99-${run.id}`}
                          type="number"
                          min="0"
                          value={editP99LatencyMs}
                          onChange={(e) => setEditP99LatencyMs(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      </div>
                      <div>
                        <label
                          htmlFor={`r15-edit-passed-${run.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Passed
                        </label>
                        <input
                          id={`r15-edit-passed-${run.id}`}
                          type="number"
                          min="0"
                          value={editPassedTests}
                          onChange={(e) => setEditPassedTests(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      </div>
                      <div>
                        <label
                          htmlFor={`r15-edit-failed-${run.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Failed
                        </label>
                        <input
                          id={`r15-edit-failed-${run.id}`}
                          type="number"
                          min="0"
                          value={editFailedTests}
                          onChange={(e) => setEditFailedTests(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      </div>
                      <div>
                        <label
                          htmlFor={`r15-edit-skipped-${run.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Skipped
                        </label>
                        <input
                          id={`r15-edit-skipped-${run.id}`}
                          type="number"
                          min="0"
                          value={editSkippedTests}
                          onChange={(e) => setEditSkippedTests(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2 py-1 text-xs"
                        />
                      </div>
                      <div className="flex items-end">
                        <button
                          type="button"
                          disabled={busyId === run.id}
                          onClick={() => void handleUpdate(run)}
                          className="w-full rounded bg-emerald-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
                        >
                          Save
                        </button>
                      </div>
                    </div>
                  )}
                </article>
              );
            })}
          </div>
        )}
      </div>
    </section>
  );
}
