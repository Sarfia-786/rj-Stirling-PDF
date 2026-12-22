import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch3Fetch,
  extractListItems,
  formatErrorMessage,
  parseCsvStrings,
  safeJsonParse,
  uiStateBadgeClasses,
  type Batch3AuthConfig,
  type PanelUiState,
} from './batch3Api';

const BASE_PATH = '/api/v2/rj_stirling_pdf/typed-mcp-server-tool-schema-contract';

export interface McpToolInvocationRecord {
  id: string;
  version?: number;
  toolName: string;
  schemaVersion: string;
  parameters?: Record<string, unknown>;
  requiresApproval: boolean;
  dependsOn?: string[];
  status?: string;
  decision?: 'APPROVE' | 'REJECT' | string;
  reason?: string;
}

interface R12McpServerPanelProps {
  auth: Batch3AuthConfig;
}

export default function R12McpServerPanel({ auth }: R12McpServerPanelProps) {
  const [invocations, setInvocations] = useState<McpToolInvocationRecord[]>([]);
  const [uiState, setUiState] = useState<PanelUiState>('loading');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [toolName, setToolName] = useState('pdf.extract_tables');
  const [schemaVersion, setSchemaVersion] = useState('1.0.0');
  const [parametersJson, setParametersJson] = useState('{"pages":[1,2],"format":"json"}');
  const [requiresApproval, setRequiresApproval] = useState(true);
  const [dependsOnCsv, setDependsOnCsv] = useState('');

  // Decision form state per active item
  const [decidingId, setDecidingId] = useState<string | null>(null);
  const [decisionValue, setDecisionValue] = useState<'APPROVE' | 'REJECT'>('APPROVE');
  const [decisionReason, setDecisionReason] = useState('Verified schema contract and parameters.');

  const computeListState = useCallback((items: McpToolInvocationRecord[], wasMutation = false): PanelUiState => {
    if (items.length === 0) {
      return 'empty';
    }
    const hasDegraded = items.some((item) => {
      const statusUpper = (item.status ?? item.decision ?? '').toUpperCase();
      return (
        statusUpper === 'REJECTED' ||
        statusUpper === 'REJECT' ||
        statusUpper === 'FAILED' ||
        statusUpper === 'PENDING_APPROVAL'
      );
    });
    if (hasDegraded) {
      return 'degraded';
    }
    return wasMutation ? 'success' : 'active';
  }, []);

  const fetchInvocations = useCallback(
    async (afterMutation = false) => {
      setUiState('loading');
      setErrorMessage(null);
      try {
        const raw = await batch3Fetch<unknown>(BASE_PATH, auth, { method: 'GET' });
        const list = extractListItems<McpToolInvocationRecord>(raw);
        setInvocations(list);
        setUiState(computeListState(list, afterMutation));
      } catch (err) {
        setErrorMessage(formatErrorMessage(err));
        setUiState('error');
      }
    },
    [auth, computeListState],
  );

  useEffect(() => {
    void fetchInvocations(false);
  }, [fetchInvocations]);

  const handleCreate = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setErrorMessage(null);
    setStatusMessage(null);

    const parsedParams = safeJsonParse<Record<string, unknown>>(parametersJson, {});
    if (!parsedParams.ok) {
      setErrorMessage(`Invalid parameters JSON: ${parsedParams.error}`);
      setUiState('error');
      return;
    }

    setSubmitting(true);
    try {
      await batch3Fetch<McpToolInvocationRecord>(BASE_PATH, auth, {
        method: 'POST',
        body: {
          toolName: toolName.trim(),
          schemaVersion: schemaVersion.trim(),
          parameters: parsedParams.value,
          requiresApproval,
          dependsOn: parseCsvStrings(dependsOnCsv),
        },
      });
      setStatusMessage(`Submitted MCP tool invocation "${toolName.trim()}".`);
      await fetchInvocations(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const handleDecision = async (item: McpToolInvocationRecord) => {
    setBusyId(item.id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<McpToolInvocationRecord>(
        `${BASE_PATH}/${encodeURIComponent(item.id)}/decision`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: item.version ?? 1,
            decision: decisionValue,
            reason: decisionReason.trim(),
          },
        },
      );
      setDecidingId(null);
      setStatusMessage(`Recorded ${decisionValue} decision for invocation ${item.id}.`);
      await fetchInvocations(true);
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
      setStatusMessage(`Deleted MCP invocation ${id}.`);
      await fetchInvocations(true);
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
      aria-labelledby="r12-mcp-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r12-mcp-heading" className="text-lg font-semibold text-slate-900">
            R43-F12 · Typed MCP Server &amp; Tool-Schema Contract
          </h2>
          <p className="text-sm text-slate-600">
            Invoke schema-validated MCP tools, manage DAG dependencies, and approve or reject gated calls.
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
            onClick={() => void fetchInvocations(false)}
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
          Attention needed: one or more tool invocations are pending approval, rejected, or failed.
        </div>
      )}

      <form
        onSubmit={handleCreate}
        aria-label="Create MCP tool invocation"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r12-tool-name" className="block text-xs font-medium text-slate-700">
            Tool Name
          </label>
          <input
            id="r12-tool-name"
            type="text"
            required
            value={toolName}
            onChange={(e) => setToolName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r12-schema-version" className="block text-xs font-medium text-slate-700">
            Schema Version
          </label>
          <input
            id="r12-schema-version"
            type="text"
            required
            value={schemaVersion}
            onChange={(e) => setSchemaVersion(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-2">
          <label htmlFor="r12-parameters" className="block text-xs font-medium text-slate-700">
            Parameters (JSON)
          </label>
          <textarea
            id="r12-parameters"
            rows={2}
            value={parametersJson}
            onChange={(e) => setParametersJson(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r12-depends-on" className="block text-xs font-medium text-slate-700">
            Depends On (comma-separated IDs)
          </label>
          <input
            id="r12-depends-on"
            type="text"
            placeholder="inv-1, inv-2"
            value={dependsOnCsv}
            onChange={(e) => setDependsOnCsv(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="flex items-end pb-1">
          <label className="inline-flex items-center gap-2 text-sm text-slate-700">
            <input
              type="checkbox"
              checked={requiresApproval}
              onChange={(e) => setRequiresApproval(e.target.checked)}
              className="h-4 w-4 rounded border-slate-300 text-indigo-600"
            />
            Requires human approval before execution
          </label>
        </div>
        <div className="md:col-span-2 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Submitting...' : 'Create Tool Invocation'}
          </button>
        </div>
      </form>

      <div aria-live="polite" className="space-y-3">
        {uiState === 'loading' && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 p-4 text-sm text-blue-700">
            Loading MCP tool invocations...
          </p>
        )}

        {uiState === 'empty' && (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            No MCP tool invocations recorded yet.
          </p>
        )}

        {invocations.length > 0 && (
          <div className="space-y-3">
            {invocations.map((item) => {
              const isDeciding = decidingId === item.id;
              return (
                <article
                  key={item.id}
                  className="rounded-lg border border-slate-200 p-4 transition hover:border-slate-300"
                >
                  <div className="flex flex-wrap items-start justify-between gap-3">
                    <div>
                      <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-sm font-semibold text-slate-900">{item.toolName}</h3>
                        <span className="rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                          schema {item.schemaVersion}
                        </span>
                        <span className="rounded bg-indigo-50 px-2 py-0.5 text-xs font-medium text-indigo-700">
                          {item.status ?? item.decision ?? (item.requiresApproval ? 'PENDING_APPROVAL' : 'ACTIVE')}
                        </span>
                        <span className="text-xs text-slate-500">v{item.version ?? 1}</span>
                      </div>
                      <p className="mt-1 text-xs text-slate-500">
                        ID: {item.id}
                        {item.dependsOn && item.dependsOn.length > 0
                          ? ` · Depends on: ${item.dependsOn.join(', ')}`
                          : ''}
                      </p>
                      {item.parameters && (
                        <pre className="mt-2 overflow-x-auto rounded bg-slate-50 p-2 text-xs text-slate-700">
                          {JSON.stringify(item.parameters)}
                        </pre>
                      )}
                      {item.reason && (
                        <p className="mt-1 text-xs text-slate-600">Decision reason: {item.reason}</p>
                      )}
                    </div>

                    <div className="flex items-center gap-2">
                      <button
                        type="button"
                        onClick={() => {
                          setDecidingId(isDeciding ? null : item.id);
                          setDecisionValue('APPROVE');
                        }}
                        className="rounded border border-indigo-200 bg-indigo-50 px-2.5 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100"
                      >
                        {isDeciding ? 'Close Decision' : 'Approve / Reject'}
                      </button>
                      <button
                        type="button"
                        disabled={busyId === item.id}
                        onClick={() => void handleDelete(item.id)}
                        className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                      >
                        Delete
                      </button>
                    </div>
                  </div>

                  {isDeciding && (
                    <div className="mt-4 grid grid-cols-1 gap-3 border-t border-slate-100 pt-3 md:grid-cols-3">
                      <div>
                        <label
                          htmlFor={`r12-decision-${item.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Decision
                        </label>
                        <select
                          id={`r12-decision-${item.id}`}
                          value={decisionValue}
                          onChange={(e) => setDecisionValue(e.target.value as 'APPROVE' | 'REJECT')}
                          className="mt-1 w-full rounded border border-slate-300 bg-white px-2.5 py-1.5 text-xs"
                        >
                          <option value="APPROVE">APPROVE</option>
                          <option value="REJECT">REJECT</option>
                        </select>
                      </div>
                      <div className="md:col-span-2">
                        <label
                          htmlFor={`r12-reason-${item.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Reason
                        </label>
                        <div className="mt-1 flex gap-2">
                          <input
                            id={`r12-reason-${item.id}`}
                            type="text"
                            value={decisionReason}
                            onChange={(e) => setDecisionReason(e.target.value)}
                            className="flex-1 rounded border border-slate-300 px-2.5 py-1.5 text-xs"
                          />
                          <button
                            type="button"
                            disabled={busyId === item.id}
                            onClick={() => void handleDecision(item)}
                            className="rounded bg-emerald-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
                          >
                            Submit Decision
                          </button>
                        </div>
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
