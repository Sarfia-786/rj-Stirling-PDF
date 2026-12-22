import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch3Fetch,
  extractListItems,
  formatErrorMessage,
  parseCsvNumbers,
  parseCsvStrings,
  uiStateBadgeClasses,
  type Batch3AuthConfig,
  type PanelUiState,
} from './batch3Api';

const BASE_PATH = '/api/v2/rj_stirling_pdf/r24-hybrid-lexical-vector-search-adapter';

export interface HybridSearchDocumentRecord {
  id: string;
  version?: number;
  documentId: string;
  title: string;
  contentText: string;
  embedding?: number[];
  tags?: string[];
  updatedAt?: string;
}

export interface HybridSearchHit {
  id?: string;
  documentId?: string;
  title?: string;
  contentText?: string;
  rrfScore?: number;
  bm25Score?: number;
  vectorScore?: number;
  score?: number;
}

interface R24HybridSearchPanelProps {
  auth: Batch3AuthConfig;
}

export default function R24HybridSearchPanel({ auth }: R24HybridSearchPanelProps) {
  const [documents, setDocuments] = useState<HybridSearchDocumentRecord[]>([]);
  const [queryHits, setQueryHits] = useState<HybridSearchHit[]>([]);
  const [hasQueried, setHasQueried] = useState(false);
  const [uiState, setUiState] = useState<PanelUiState>('loading');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [querying, setQuerying] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create document state
  const [documentId, setDocumentId] = useState('pdf-spec-001');
  const [title, setTitle] = useState('PDF/A-2b Archival Compliance Guide');
  const [contentText, setContentText] = useState(
    'Embedded fonts, sRGB color profiles, and XMP metadata are mandatory for PDF/A-2b.',
  );
  const [embeddingCsv, setEmbeddingCsv] = useState('0.12, 0.84, 0.33, 0.51');
  const [tagsCsv, setTagsCsv] = useState('pdfa, compliance, archival');

  // Edit document state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editTitle, setEditTitle] = useState('');
  const [editContentText, setEditContentText] = useState('');
  const [editEmbeddingCsv, setEditEmbeddingCsv] = useState('');

  // Hybrid query state
  const [queryText, setQueryText] = useState('embedded fonts archival compliance');
  const [queryEmbeddingCsv, setQueryEmbeddingCsv] = useState('0.11, 0.82, 0.35, 0.49');
  const [topK, setTopK] = useState('5');

  const computeListState = useCallback(
    (items: HybridSearchDocumentRecord[], wasMutation = false): PanelUiState => {
      if (items.length === 0) {
        return 'empty';
      }
      const missingEmbeddings = items.some((doc) => !doc.embedding || doc.embedding.length === 0);
      if (missingEmbeddings) {
        return 'degraded';
      }
      return wasMutation ? 'success' : 'active';
    },
    [],
  );

  const fetchDocuments = useCallback(
    async (afterMutation = false) => {
      setUiState('loading');
      setErrorMessage(null);
      try {
        const raw = await batch3Fetch<unknown>(`${BASE_PATH}/documents`, auth, { method: 'GET' });
        const list = extractListItems<HybridSearchDocumentRecord>(raw);
        setDocuments(list);
        setUiState(computeListState(list, afterMutation));
      } catch (err) {
        setErrorMessage(formatErrorMessage(err));
        setUiState('error');
      }
    },
    [auth, computeListState],
  );

  useEffect(() => {
    void fetchDocuments(false);
  }, [fetchDocuments]);

  const handleCreate = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setSubmitting(true);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<HybridSearchDocumentRecord>(`${BASE_PATH}/documents`, auth, {
        method: 'POST',
        body: {
          documentId: documentId.trim(),
          title: title.trim(),
          contentText: contentText.trim(),
          embedding: parseCsvNumbers(embeddingCsv),
          tags: parseCsvStrings(tagsCsv),
        },
      });
      setStatusMessage(`Indexed document "${title.trim()}".`);
      await fetchDocuments(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setSubmitting(false);
    }
  };

  const beginEdit = (doc: HybridSearchDocumentRecord) => {
    setEditingId(doc.id);
    setEditTitle(doc.title);
    setEditContentText(doc.contentText);
    setEditEmbeddingCsv((doc.embedding ?? []).join(', '));
    setErrorMessage(null);
  };

  const handleUpdate = async (doc: HybridSearchDocumentRecord) => {
    setBusyId(doc.id);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      await batch3Fetch<HybridSearchDocumentRecord>(
        `${BASE_PATH}/documents/${encodeURIComponent(doc.id)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: doc.version ?? 1,
            title: editTitle.trim(),
            contentText: editContentText.trim(),
            embedding: parseCsvNumbers(editEmbeddingCsv),
          },
        },
      );
      setEditingId(null);
      setStatusMessage(`Updated indexed document ${doc.id}.`);
      await fetchDocuments(true);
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
      await batch3Fetch<void>(`${BASE_PATH}/documents/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setStatusMessage(`Deleted document ${id} from hybrid index.`);
      await fetchDocuments(true);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setBusyId(null);
    }
  };

  const handleHybridQuery = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setQuerying(true);
    setErrorMessage(null);
    setStatusMessage(null);

    try {
      const raw = await batch3Fetch<unknown>(`${BASE_PATH}/query`, auth, {
        method: 'POST',
        body: {
          queryText: queryText.trim(),
          queryEmbedding: parseCsvNumbers(queryEmbeddingCsv),
          topK: Number(topK),
        },
      });
      const hits = extractListItems<HybridSearchHit>(raw);
      setQueryHits(hits);
      setHasQueried(true);
      setUiState(hits.length > 0 ? 'success' : 'degraded');
      setStatusMessage(`Hybrid BM25 + vector RRF query returned ${hits.length} result(s).`);
    } catch (err) {
      setErrorMessage(formatErrorMessage(err));
      setUiState('error');
    } finally {
      setQuerying(false);
    }
  };

  return (
    <section
      role="region"
      aria-labelledby="r24-hybrid-search-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r24-hybrid-search-heading" className="text-lg font-semibold text-slate-900">
            R43-F14 · R24 Hybrid Lexical-Vector Search Adapter
          </h2>
          <p className="text-sm text-slate-600">
            Manage indexed PDF documents with dense embeddings and run BM25 + vector RRF hybrid queries.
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
            onClick={() => void fetchDocuments(false)}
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
          Degraded search recall: either indexed documents lack vector embeddings or the latest hybrid query returned 0 hits.
        </div>
      )}

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <form
          onSubmit={handleCreate}
          aria-label="Index hybrid search document"
          className="space-y-3 rounded-lg border border-slate-200 bg-slate-50 p-4"
        >
          <h3 className="text-sm font-semibold text-slate-800">Index New Document</h3>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label htmlFor="r24-doc-id" className="block text-xs font-medium text-slate-700">
                Document ID
              </label>
              <input
                id="r24-doc-id"
                type="text"
                required
                value={documentId}
                onChange={(e) => setDocumentId(e.target.value)}
                className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
              />
            </div>
            <div>
              <label htmlFor="r24-tags" className="block text-xs font-medium text-slate-700">
                Tags (comma-separated)
              </label>
              <input
                id="r24-tags"
                type="text"
                value={tagsCsv}
                onChange={(e) => setTagsCsv(e.target.value)}
                className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
              />
            </div>
          </div>
          <div>
            <label htmlFor="r24-title" className="block text-xs font-medium text-slate-700">
              Title
            </label>
            <input
              id="r24-title"
              type="text"
              required
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="r24-content" className="block text-xs font-medium text-slate-700">
              Content Text
            </label>
            <textarea
              id="r24-content"
              rows={2}
              required
              value={contentText}
              onChange={(e) => setContentText(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="r24-embedding" className="block text-xs font-medium text-slate-700">
              Embedding Vector (comma-separated floats)
            </label>
            <input
              id="r24-embedding"
              type="text"
              required
              value={embeddingCsv}
              onChange={(e) => setEmbeddingCsv(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-xs text-slate-900"
            />
          </div>
          <div className="flex justify-end">
            <button
              type="submit"
              disabled={submitting}
              className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
            >
              {submitting ? 'Indexing...' : 'Index Document'}
            </button>
          </div>
        </form>

        <form
          onSubmit={handleHybridQuery}
          aria-label="Run hybrid BM25 and vector RRF query"
          className="space-y-3 rounded-lg border border-indigo-200 bg-indigo-50/40 p-4"
        >
          <h3 className="text-sm font-semibold text-indigo-950">Hybrid BM25 + Vector RRF Query</h3>
          <div>
            <label htmlFor="r24-query-text" className="block text-xs font-medium text-slate-700">
              Lexical Query Text (BM25)
            </label>
            <input
              id="r24-query-text"
              type="text"
              required
              value={queryText}
              onChange={(e) => setQueryText(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="r24-query-embedding" className="block text-xs font-medium text-slate-700">
              Query Embedding Vector (comma-separated floats)
            </label>
            <input
              id="r24-query-embedding"
              type="text"
              value={queryEmbeddingCsv}
              onChange={(e) => setQueryEmbeddingCsv(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-xs text-slate-900"
            />
          </div>
          <div>
            <label htmlFor="r24-topk" className="block text-xs font-medium text-slate-700">
              Top K Results
            </label>
            <input
              id="r24-topk"
              type="number"
              min="1"
              max="50"
              required
              value={topK}
              onChange={(e) => setTopK(e.target.value)}
              className="mt-1 w-28 rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
            />
          </div>
          <div className="flex justify-end">
            <button
              type="submit"
              disabled={querying}
              className="rounded-md bg-emerald-600 px-4 py-2 text-sm font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
            >
              {querying ? 'Searching...' : 'Run Hybrid Query'}
            </button>
          </div>

          {hasQueried && (
            <div aria-live="polite" className="mt-3 space-y-2 border-t border-indigo-200 pt-3">
              <h4 className="text-xs font-semibold uppercase tracking-wide text-indigo-900">
                Ranked Hits ({queryHits.length})
              </h4>
              {queryHits.length === 0 ? (
                <p className="text-xs text-slate-600">No matching documents returned.</p>
              ) : (
                <ul className="space-y-2">
                  {queryHits.map((hit, idx) => (
                    <li
                      key={hit.id ?? hit.documentId ?? String(idx)}
                      className="rounded border border-indigo-100 bg-white p-2.5 text-xs"
                    >
                      <div className="flex items-center justify-between gap-2 font-semibold text-slate-900">
                        <span>
                          #{idx + 1} · {hit.title ?? hit.documentId ?? hit.id}
                        </span>
                        <span className="font-mono text-emerald-700">
                          RRF: {(hit.rrfScore ?? hit.score ?? 0).toFixed(4)}
                        </span>
                      </div>
                      {hit.contentText && (
                        <p className="mt-1 line-clamp-2 text-slate-600">{hit.contentText}</p>
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </div>
          )}
        </form>
      </div>

      <div aria-live="polite" className="space-y-3">
        <h3 className="text-sm font-semibold text-slate-800">Indexed Documents ({documents.length})</h3>

        {uiState === 'loading' && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 p-4 text-sm text-blue-700">
            Loading hybrid search documents...
          </p>
        )}

        {uiState === 'empty' && (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            No documents indexed yet. Add a document above to populate lexical and vector indexes.
          </p>
        )}

        {documents.length > 0 && (
          <div className="space-y-3">
            {documents.map((doc) => {
              const isEditing = editingId === doc.id;
              return (
                <article key={doc.id} className="rounded-lg border border-slate-200 p-4">
                  {isEditing ? (
                    <div className="space-y-3">
                      <div>
                        <label
                          htmlFor={`r24-edit-title-${doc.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Title
                        </label>
                        <input
                          id={`r24-edit-title-${doc.id}`}
                          type="text"
                          value={editTitle}
                          onChange={(e) => setEditTitle(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2.5 py-1.5 text-sm"
                        />
                      </div>
                      <div>
                        <label
                          htmlFor={`r24-edit-content-${doc.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Content Text
                        </label>
                        <textarea
                          id={`r24-edit-content-${doc.id}`}
                          rows={2}
                          value={editContentText}
                          onChange={(e) => setEditContentText(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2.5 py-1.5 text-sm"
                        />
                      </div>
                      <div>
                        <label
                          htmlFor={`r24-edit-emb-${doc.id}`}
                          className="block text-xs font-medium text-slate-700"
                        >
                          Embedding (comma-separated floats)
                        </label>
                        <input
                          id={`r24-edit-emb-${doc.id}`}
                          type="text"
                          value={editEmbeddingCsv}
                          onChange={(e) => setEditEmbeddingCsv(e.target.value)}
                          className="mt-1 w-full rounded border border-slate-300 px-2.5 py-1.5 font-mono text-xs"
                        />
                      </div>
                      <div className="flex justify-end gap-2">
                        <button
                          type="button"
                          disabled={busyId === doc.id}
                          onClick={() => void handleUpdate(doc)}
                          className="rounded bg-emerald-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-emerald-700 disabled:opacity-50"
                        >
                          Save Changes
                        </button>
                        <button
                          type="button"
                          onClick={() => setEditingId(null)}
                          className="rounded border border-slate-300 px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50"
                        >
                          Cancel
                        </button>
                      </div>
                    </div>
                  ) : (
                    <div className="flex flex-wrap items-start justify-between gap-3">
                      <div className="max-w-3xl">
                        <div className="flex flex-wrap items-center gap-2">
                          <h4 className="text-sm font-semibold text-slate-900">{doc.title}</h4>
                          <span className="rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                            {doc.documentId}
                          </span>
                          <span className="text-xs text-slate-500">v{doc.version ?? 1}</span>
                        </div>
                        <p className="mt-1 text-sm text-slate-700">{doc.contentText}</p>
                        <div className="mt-2 flex flex-wrap items-center gap-2 text-xs text-slate-500">
                          <span>ID: {doc.id}</span>
                          <span>· dims: {doc.embedding?.length ?? 0}</span>
                          {doc.tags && doc.tags.length > 0 && (
                            <span>· tags: {doc.tags.join(', ')}</span>
                          )}
                        </div>
                      </div>
                      <div className="flex items-center gap-2">
                        <button
                          type="button"
                          onClick={() => beginEdit(doc)}
                          className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                        >
                          Update
                        </button>
                        <button
                          type="button"
                          disabled={busyId === doc.id}
                          onClick={() => void handleDelete(doc.id)}
                          className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                        >
                          Delete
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
