import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch6AuthConfig,
  Batch6UiState,
  batch6Fetch,
  extractCollection,
  getUiStateBadgeClasses,
  isBatch6ApiError,
} from './batch6Api';

const BASE_URL = '/api/v2/rj_stirling_pdf/r34-neural-ocr-r43-attachment-ingestion';

export interface OcrIngestionRecord {
  id: string;
  version?: number;
  filename: string;
  mimeType: string;
  sizeBytes: number;
  languageCode: string;
  extractedText?: string;
  quarantined: boolean;
  status: string;
  createdAt?: string;
  updatedAt?: string;
}

interface R30OcrIngestionPanelProps {
  auth: Batch6AuthConfig;
}

const MIME_OPTIONS = [
  'application/pdf',
  'image/png',
  'image/jpeg',
  'image/tiff',
  'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
];

const STATUS_OPTIONS = ['INGESTED', 'PROCESSING_OCR', 'INDEXED', 'QUARANTINED', 'FAILED'];

export default function R30OcrIngestionPanel({ auth }: R30OcrIngestionPanelProps) {
  const [records, setRecords] = useState<OcrIngestionRecord[]>([]);
  const [uiState, setUiState] = useState<Batch6UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading OCR & attachment records...');
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);

  const [filename, setFilename] = useState<string>('');
  const [mimeType, setMimeType] = useState<string>('application/pdf');
  const [sizeBytes, setSizeBytes] = useState<number>(245760);
  const [languageCode, setLanguageCode] = useState<string>('eng');
  const [extractedText, setExtractedText] = useState<string>('');

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStatus, setEditStatus] = useState<string>('INDEXED');
  const [editQuarantined, setEditQuarantined] = useState<boolean>(false);
  const [editVersion, setEditVersion] = useState<number>(1);

  const loadRecords = useCallback(async () => {
    setUiState('loading');
    setStatusMessage('Fetching neural OCR & attachment ingestion records...');
    try {
      const res = await batch6Fetch<unknown>(BASE_URL, auth, { method: 'GET' });
      const items = extractCollection<OcrIngestionRecord>(res.data);
      setRecords(items);
      setLastCorrelationId(res.correlationId);
      if (res.degraded) {
        setUiState('degraded');
        setStatusMessage('Loaded in degraded mode; OCR worker pool is running on fallback queue.');
      } else if (items.length === 0) {
        setUiState('empty');
        setStatusMessage('No ingested attachments or OCR jobs found.');
      } else {
        setUiState('active');
        setStatusMessage(`Loaded ${items.length} OCR ingestion record(s).`);
      }
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to load OCR ingestion records.');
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
    setStatusMessage('Submitting attachment for neural OCR ingestion...');
    try {
      const res = await batch6Fetch<OcrIngestionRecord>(BASE_URL, auth, {
        method: 'POST',
        body: {
          filename: filename.trim(),
          mimeType,
          sizeBytes,
          languageCode: languageCode.trim(),
          extractedText: extractedText.trim(),
        },
      });
      setLastCorrelationId(res.correlationId);
      setFilename('');
      setExtractedText('');
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(
        res.degraded
          ? 'Attachment ingested in degraded OCR queue.'
          : 'Attachment ingested for neural OCR successfully.',
      );
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to ingest attachment.');
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const startEdit = (record: OcrIngestionRecord) => {
    setEditingId(String(record.id));
    setEditStatus(record.status || 'INDEXED');
    setEditQuarantined(Boolean(record.quarantined));
    setEditVersion(typeof record.version === 'number' ? record.version : 1);
  };

  const handleUpdate = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Updating OCR ingestion record ${id}...`);
    try {
      const res = await batch6Fetch<OcrIngestionRecord>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: editVersion,
            status: editStatus,
            quarantined: editQuarantined,
          },
        },
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Updated OCR ingestion record ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to update OCR ingestion record ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleDelete = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Deleting OCR ingestion record ${id}...`);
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
      setStatusMessage(`Deleted OCR ingestion record ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to delete OCR ingestion record ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <section
      aria-labelledby="r30-heading"
      aria-busy={uiState === 'loading'}
      data-ui-state={uiState}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r30-heading" className="text-lg font-semibold text-slate-900">
            R43-F30: Neural OCR &amp; Attachment Ingestion
          </h2>
          <p className="text-sm text-slate-600">
            Ingest email and upload attachments, inspect OCR text extraction, and manage quarantine state.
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
        aria-label="Ingest attachment for neural OCR"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r30-filename" className="block text-xs font-semibold text-slate-700">
            Filename
          </label>
          <input
            id="r30-filename"
            type="text"
            required
            value={filename}
            onChange={(e) => setFilename(e.target.value)}
            placeholder="scanned-invoice-2026.pdf"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r30-mime" className="block text-xs font-semibold text-slate-700">
            MIME Type
          </label>
          <select
            id="r30-mime"
            value={mimeType}
            onChange={(e) => setMimeType(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {MIME_OPTIONS.map((mt) => (
              <option key={mt} value={mt}>
                {mt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r30-size" className="block text-xs font-semibold text-slate-700">
            Size (Bytes)
          </label>
          <input
            id="r30-size"
            type="number"
            min={1}
            required
            value={sizeBytes}
            onChange={(e) => setSizeBytes(Math.max(1, Number.parseInt(e.target.value, 10) || 1))}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r30-lang" className="block text-xs font-semibold text-slate-700">
            Language Code
          </label>
          <input
            id="r30-lang"
            type="text"
            required
            value={languageCode}
            onChange={(e) => setLanguageCode(e.target.value)}
            placeholder="eng"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r30-text" className="block text-xs font-semibold text-slate-700">
            Extracted Text (Optional Pre-Seed)
          </label>
          <textarea
            id="r30-text"
            rows={3}
            value={extractedText}
            onChange={(e) => setExtractedText(e.target.value)}
            placeholder="Optional extracted OCR text or leave blank for worker extraction..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2 flex justify-end">
          <button
            type="submit"
            disabled={isSubmitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {isSubmitting ? 'Ingesting...' : 'Ingest Attachment'}
          </button>
        </div>
      </form>

      <div aria-label="OCR ingestion records list" className="overflow-x-auto">
        {records.length === 0 ? (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            {uiState === 'loading'
              ? 'Loading OCR ingestion records...'
              : 'No attachments ingested yet.'}
          </p>
        ) : (
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Attachment</th>
                <th scope="col" className="px-3 py-2">OCR Preview</th>
                <th scope="col" className="px-3 py-2">Quarantine / Status</th>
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
                      <div className="font-semibold text-slate-900">{rec.filename}</div>
                      <div className="font-mono text-xs text-slate-500">
                        {rec.mimeType} · {rec.sizeBytes.toLocaleString()} B · {rec.languageCode}
                      </div>
                    </td>
                    <td className="px-3 py-3 align-top text-xs text-slate-700 max-w-md">
                      {rec.extractedText || (
                        <span className="italic text-slate-400">Pending extraction</span>
                      )}
                    </td>
                    <td className="px-3 py-3 align-top">
                      {isEditing ? (
                        <div className="flex flex-col gap-2">
                          <label className="flex items-center gap-1.5 text-xs text-slate-700">
                            <input
                              type="checkbox"
                              checked={editQuarantined}
                              onChange={(e) => setEditQuarantined(e.target.checked)}
                            />
                            Quarantined
                          </label>
                          <label className="sr-only" htmlFor={`r30-status-${idStr}`}>
                            Status
                          </label>
                          <select
                            id={`r30-status-${idStr}`}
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
                            {rec.quarantined ? 'Quarantined' : 'Clean'} · v{rec.version ?? 1}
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
