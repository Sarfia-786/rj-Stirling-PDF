import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch6AuthConfig,
  Batch6UiState,
  batch6Fetch,
  extractCollection,
  getUiStateBadgeClasses,
  isBatch6ApiError,
} from './batch6Api';

const BASE_URL = '/api/v2/rj_stirling_pdf/r42-lightrag-multi-hop-context-enrichment';

export interface LightRagRecord {
  id: string;
  version?: number;
  graphName: string;
  entitySeed: string;
  maxHops: number;
  contextQuery: string;
  status: string;
  createdAt?: string;
  updatedAt?: string;
}

interface R28LightRagPanelProps {
  auth: Batch6AuthConfig;
}

const STATUS_OPTIONS = ['PENDING', 'INDEXING', 'ENRICHED', 'STALE', 'FAILED'];

export default function R28LightRagPanel({ auth }: R28LightRagPanelProps) {
  const [records, setRecords] = useState<LightRagRecord[]>([]);
  const [uiState, setUiState] = useState<Batch6UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading LightRAG enrichment jobs...');
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);

  const [graphName, setGraphName] = useState<string>('enterprise-pdf-kg');
  const [entitySeed, setEntitySeed] = useState<string>('');
  const [maxHops, setMaxHops] = useState<number>(3);
  const [contextQuery, setContextQuery] = useState<string>('');

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editMaxHops, setEditMaxHops] = useState<number>(3);
  const [editStatus, setEditStatus] = useState<string>('ENRICHED');
  const [editVersion, setEditVersion] = useState<number>(1);

  const loadRecords = useCallback(async () => {
    setUiState('loading');
    setStatusMessage('Fetching LightRAG multi-hop enrichment records...');
    try {
      const res = await batch6Fetch<unknown>(BASE_URL, auth, { method: 'GET' });
      const items = extractCollection<LightRagRecord>(res.data);
      setRecords(items);
      setLastCorrelationId(res.correlationId);
      if (res.degraded) {
        setUiState('degraded');
        setStatusMessage('Loaded in degraded mode; graph traversal depth may be capped.');
      } else if (items.length === 0) {
        setUiState('empty');
        setStatusMessage('No LightRAG enrichment jobs found.');
      } else {
        setUiState('active');
        setStatusMessage(`Loaded ${items.length} LightRAG enrichment record(s).`);
      }
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to load LightRAG enrichment records.');
      }
    }
  }, [auth]);

  useEffect(() => {
    void loadRecords();
  }, [loadRecords]);

  const handleCreate = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage('Creating LightRAG multi-hop enrichment job...');
    try {
      const res = await batch6Fetch<LightRagRecord>(BASE_URL, auth, {
        method: 'POST',
        body: {
          graphName: graphName.trim(),
          entitySeed: entitySeed.trim(),
          maxHops,
          contextQuery: contextQuery.trim(),
        },
      });
      setLastCorrelationId(res.correlationId);
      setEntitySeed('');
      setContextQuery('');
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(
        res.degraded
          ? 'Enrichment job created in degraded graph mode.'
          : 'LightRAG multi-hop enrichment job created successfully.',
      );
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to create LightRAG enrichment job.');
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const startEdit = (record: LightRagRecord) => {
    setEditingId(String(record.id));
    setEditMaxHops(typeof record.maxHops === 'number' ? record.maxHops : 2);
    setEditStatus(record.status || 'ENRICHED');
    setEditVersion(typeof record.version === 'number' ? record.version : 1);
  };

  const handleUpdate = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Updating enrichment job ${id}...`);
    try {
      const res = await batch6Fetch<LightRagRecord>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: editVersion,
            maxHops: editMaxHops,
            status: editStatus,
          },
        },
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Updated LightRAG job ${id} (maxHops=${editMaxHops}, status=${editStatus}).`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to update LightRAG job ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleDelete = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Deleting enrichment job ${id}...`);
    try {
      const res = await batch6Fetch<void>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        { method: 'DELETE' },
      );
      setLastCorrelationId(res.correlationId);
      if (editingId === id) {
        setEditingId(null);
      }
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Deleted LightRAG job ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to delete LightRAG job ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <section
      aria-labelledby="r28-heading"
      aria-busy={uiState === 'loading'}
      data-ui-state={uiState}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r28-heading" className="text-lg font-semibold text-slate-900">
            R43-F28: LightRAG Multi-Hop Context Enrichment
          </h2>
          <p className="text-sm text-slate-600">
            Orchestrate knowledge-graph multi-hop entity traversals and context enrichment runs.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <span
            className={`inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold uppercase tracking-wide ${getUiStateBadgeClasses(uiState)}`}
          >
            {uiState}
          </span>
          <button
            type="button"
            onClick={() => void loadRecords()}
            disabled={uiState === 'loading' || isSubmitting}
            className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </header>

      <div
        role={uiState === 'error' ? 'alert' : 'status'}
        aria-live="polite"
        className={`rounded-lg border px-4 py-3 text-sm ${getUiStateBadgeClasses(uiState)}`}
      >
        <div className="flex flex-wrap items-center justify-between gap-2">
          <span>{statusMessage}</span>
          {lastCorrelationId && (
            <span className="font-mono text-xs opacity-80">
              Correlation: {lastCorrelationId}
            </span>
          )}
        </div>
      </div>

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create LightRAG enrichment job"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r28-graph" className="block text-xs font-semibold text-slate-700">
            Graph Name
          </label>
          <input
            id="r28-graph"
            type="text"
            required
            value={graphName}
            onChange={(e) => setGraphName(e.target.value)}
            placeholder="enterprise-pdf-kg"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r28-seed" className="block text-xs font-semibold text-slate-700">
            Entity Seed
          </label>
          <input
            id="r28-seed"
            type="text"
            required
            value={entitySeed}
            onChange={(e) => setEntitySeed(e.target.value)}
            placeholder="Contract#2026-MSA"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r28-hops" className="block text-xs font-semibold text-slate-700">
            Max Hops (1-6)
          </label>
          <input
            id="r28-hops"
            type="number"
            min={1}
            max={6}
            required
            value={maxHops}
            onChange={(e) => setMaxHops(Math.max(1, Number.parseInt(e.target.value, 10) || 1))}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-3">
          <label htmlFor="r28-query" className="block text-xs font-semibold text-slate-700">
            Context Query
          </label>
          <textarea
            id="r28-query"
            rows={2}
            required
            value={contextQuery}
            onChange={(e) => setContextQuery(e.target.value)}
            placeholder="Trace indemnity clauses and cross-referenced addenda across linked PDFs..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-3 flex justify-end">
          <button
            type="submit"
            disabled={isSubmitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {isSubmitting ? 'Running...' : 'Launch Multi-Hop Enrichment'}
          </button>
        </div>
      </form>

      <div aria-label="LightRAG enrichment jobs list" className="overflow-x-auto">
        {records.length === 0 ? (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            {uiState === 'loading'
              ? 'Loading LightRAG jobs...'
              : 'No enrichment runs yet. Launch one above.'}
          </p>
        ) : (
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Graph &amp; Seed</th>
                <th scope="col" className="px-3 py-2">Context Query</th>
                <th scope="col" className="px-3 py-2">Hops / Status</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {records.map((rec) => {
                const idStr = String(rec.id);
                const isEditing = editingId === idStr;
                return (
                  <tr key={idStr} className="hover:bg-slate-50">
                    <td className="px-3 py-3 align-top">
                      <div className="font-semibold text-slate-900">{rec.graphName}</div>
                      <div className="font-mono text-xs text-slate-500">{rec.entitySeed}</div>
                    </td>
                    <td className="px-3 py-3 align-top text-xs text-slate-700 max-w-md">
                      {rec.contextQuery}
                    </td>
                    <td className="px-3 py-3 align-top">
                      {isEditing ? (
                        <div className="flex flex-col gap-2">
                          <label className="text-xs text-slate-600">
                            Max Hops:
                            <input
                              type="number"
                              min={1}
                              max={6}
                              value={editMaxHops}
                              onChange={(e) =>
                                setEditMaxHops(Math.max(1, Number.parseInt(e.target.value, 10) || 1))
                              }
                              className="ml-1 w-16 rounded border border-slate-300 px-1.5 py-0.5 text-xs"
                            />
                          </label>
                          <label className="sr-only" htmlFor={`r28-status-${idStr}`}>
                            Status
                          </label>
                          <select
                            id={`r28-status-${idStr}`}
                            value={editStatus}
                            onChange={(e) => setEditStatus(e.target.value)}
                            className="rounded border border-slate-300 px-2 py-1 text-xs"
                          >
                            {STATUS_OPTIONS.map((st) => (
                              <option key={st} value={st}>
                                {st}
                              </option>
                            ))}
                          </select>
                          <label className="text-xs text-slate-600">
                            Version:
                            <input
                              type="number"
                              min={0}
                              value={editVersion}
                              onChange={(e) =>
                                setEditVersion(Number.parseInt(e.target.value, 10) || 0)
                              }
                              className="ml-1 w-16 rounded border border-slate-300 px-1.5 py-0.5 text-xs"
                            />
                          </label>
                        </div>
                      ) : (
                        <div className="space-y-1">
                          <span className="inline-flex rounded-full bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-800">
                            {rec.status}
                          </span>
                          <div className="text-xs text-slate-600">
                            {rec.maxHops} hop(s) · v{rec.version ?? 1}
                          </div>
                        </div>
                      )}
                    </td>
                    <td className="px-3 py-3 align-top text-right">
                      <div className="flex justify-end gap-2">
                        {isEditing ? (
                          <>
                            <button
                              type="button"
                              disabled={isSubmitting}
                              onClick={() => void handleUpdate(idStr)}
                              className="rounded bg-emerald-600 px-2.5 py-1 text-xs font-semibold text-white hover:bg-emerald-700 disabled:opacity-50"
                            >
                              Save
                            </button>
                            <button
                              type="button"
                              onClick={() => setEditingId(null)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100"
                            >
                              Cancel
                            </button>
                          </>
                        ) : (
                          <>
                            <button
                              type="button"
                              onClick={() => startEdit(rec)}
                              className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100"
                            >
                              Edit
                            </button>
                            <button
                              type="button"
                              disabled={isSubmitting}
                              onClick={() => void handleDelete(idStr)}
                              className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                            >
                              Delete
                            </button>
                          </>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </div>
    </section>
  );
}
