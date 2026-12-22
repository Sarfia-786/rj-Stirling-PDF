import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch6AuthConfig,
  Batch6UiState,
  batch6Fetch,
  extractCollection,
  getUiStateBadgeClasses,
  isBatch6ApiError,
} from './batch6Api';

const BASE_URL = '/api/v2/rj_stirling_pdf/r02-multilingual-tts-r10-voice-command-mode';

export interface VoiceTtsRecord {
  id: string;
  version?: number;
  textContent: string;
  locale: string;
  voiceId: string;
  speedRate: number;
  ssmlMode: boolean;
  status: string;
  createdAt?: string;
  updatedAt?: string;
}

interface R29VoiceTtsPanelProps {
  auth: Batch6AuthConfig;
}

const LOCALE_OPTIONS = ['en-US', 'en-GB', 'es-ES', 'fr-FR', 'de-DE', 'hi-IN', 'ja-JP', 'zh-CN'];
const STATUS_OPTIONS = ['QUEUED', 'SYNTHESIZING', 'READY', 'PLAYED', 'FAILED'];

export default function R29VoiceTtsPanel({ auth }: R29VoiceTtsPanelProps) {
  const [records, setRecords] = useState<VoiceTtsRecord[]>([]);
  const [uiState, setUiState] = useState<Batch6UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading TTS & voice command jobs...');
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);

  const [textContent, setTextContent] = useState<string>('');
  const [locale, setLocale] = useState<string>('en-US');
  const [voiceId, setVoiceId] = useState<string>('neural-studio-a');
  const [speedRate, setSpeedRate] = useState<number>(1.0);
  const [ssmlMode, setSsmlMode] = useState<boolean>(false);

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editStatus, setEditStatus] = useState<string>('READY');
  const [editSpeedRate, setEditSpeedRate] = useState<number>(1.0);
  const [editVersion, setEditVersion] = useState<number>(1);

  const loadRecords = useCallback(async () => {
    setUiState('loading');
    setStatusMessage('Fetching multilingual TTS & voice command records...');
    try {
      const res = await batch6Fetch<unknown>(BASE_URL, auth, { method: 'GET' });
      const items = extractCollection<VoiceTtsRecord>(res.data);
      setRecords(items);
      setLastCorrelationId(res.correlationId);
      if (res.degraded) {
        setUiState('degraded');
        setStatusMessage('Loaded in degraded mode; neural voice synthesis fallback active.');
      } else if (items.length === 0) {
        setUiState('empty');
        setStatusMessage('No TTS or voice command jobs found.');
      } else {
        setUiState('active');
        setStatusMessage(`Loaded ${items.length} voice/TTS record(s).`);
      }
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to load voice/TTS records.');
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
    setStatusMessage('Submitting multilingual TTS synthesis request...');
    try {
      const res = await batch6Fetch<VoiceTtsRecord>(BASE_URL, auth, {
        method: 'POST',
        body: {
          textContent: textContent.trim(),
          locale,
          voiceId: voiceId.trim(),
          speedRate,
          ssmlMode,
        },
      });
      setLastCorrelationId(res.correlationId);
      setTextContent('');
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(
        res.degraded
          ? 'TTS job created with degraded fallback voice.'
          : 'TTS & voice command job created successfully.',
      );
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage('Failed to create TTS job.');
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const startEdit = (record: VoiceTtsRecord) => {
    setEditingId(String(record.id));
    setEditStatus(record.status || 'READY');
    setEditSpeedRate(typeof record.speedRate === 'number' ? record.speedRate : 1.0);
    setEditVersion(typeof record.version === 'number' ? record.version : 1);
  };

  const handleUpdate = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Updating voice/TTS job ${id}...`);
    try {
      const res = await batch6Fetch<VoiceTtsRecord>(
        `${BASE_URL}/${encodeURIComponent(id)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: editVersion,
            status: editStatus,
            speedRate: editSpeedRate,
          },
        },
      );
      setLastCorrelationId(res.correlationId);
      setEditingId(null);
      await loadRecords();
      setUiState(res.degraded ? 'degraded' : 'success');
      setStatusMessage(`Updated voice/TTS job ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to update voice/TTS job ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleDelete = async (id: string) => {
    setIsSubmitting(true);
    setUiState('loading');
    setStatusMessage(`Deleting voice/TTS job ${id}...`);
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
      setStatusMessage(`Deleted voice/TTS job ${id}.`);
    } catch (err) {
      if (isBatch6ApiError(err)) {
        setLastCorrelationId(err.correlationId);
        setUiState(err.degraded ? 'degraded' : 'error');
        setStatusMessage(`[${err.code}] ${err.message}`);
      } else {
        setUiState('error');
        setStatusMessage(`Failed to delete voice/TTS job ${id}.`);
      }
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <section
      aria-labelledby="r29-heading"
      aria-busy={uiState === 'loading'}
      data-ui-state={uiState}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r29-heading" className="text-lg font-semibold text-slate-900">
            R43-F29: Multilingual TTS &amp; Voice Command Mode
          </h2>
          <p className="text-sm text-slate-600">
            Synthesize multilingual PDF narrations, SSML scripts, and interactive voice commands.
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
        aria-label="Create multilingual TTS job"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r29-locale" className="block text-xs font-semibold text-slate-700">
            Locale
          </label>
          <select
            id="r29-locale"
            value={locale}
            onChange={(e) => setLocale(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {LOCALE_OPTIONS.map((loc) => (
              <option key={loc} value={loc}>
                {loc}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r29-voice" className="block text-xs font-semibold text-slate-700">
            Voice ID
          </label>
          <input
            id="r29-voice"
            type="text"
            required
            value={voiceId}
            onChange={(e) => setVoiceId(e.target.value)}
            placeholder="neural-studio-a"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r29-speed" className="block text-xs font-semibold text-slate-700">
            Speed Rate (0.5 - 2.0)
          </label>
          <input
            id="r29-speed"
            type="number"
            step="0.1"
            min={0.5}
            max={2.0}
            required
            value={speedRate}
            onChange={(e) => setSpeedRate(Number.parseFloat(e.target.value) || 1.0)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-3">
          <label htmlFor="r29-text" className="block text-xs font-semibold text-slate-700">
            Text Content / SSML Script
          </label>
          <textarea
            id="r29-text"
            rows={3}
            required
            value={textContent}
            onChange={(e) => setTextContent(e.target.value)}
            placeholder="Read page 1 summary aloud or enter <speak>...</speak> SSML..."
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="flex items-center gap-2 md:col-span-2">
          <input
            id="r29-ssml"
            type="checkbox"
            checked={ssmlMode}
            onChange={(e) => setSsmlMode(e.target.checked)}
            className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
          />
          <label htmlFor="r29-ssml" className="text-sm font-medium text-slate-700">
            Enable SSML Markup Mode
          </label>
        </div>

        <div className="flex justify-end">
          <button
            type="submit"
            disabled={isSubmitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {isSubmitting ? 'Synthesizing...' : 'Create TTS Job'}
          </button>
        </div>
      </form>

      <div aria-label="Voice and TTS jobs list" className="overflow-x-auto">
        {records.length === 0 ? (
          <p className="rounded-lg border border-dashed border-slate-300 p-6 text-center text-sm text-slate-500">
            {uiState === 'loading'
              ? 'Loading voice & TTS jobs...'
              : 'No TTS or voice command jobs yet.'}
          </p>
        ) : (
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Voice Profile</th>
                <th scope="col" className="px-3 py-2">Content</th>
                <th scope="col" className="px-3 py-2">Speed / Status</th>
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
                      <div className="font-semibold text-slate-900">{rec.voiceId}</div>
                      <div className="text-xs text-slate-500">
                        {rec.locale} · {rec.ssmlMode ? 'SSML' : 'Plain Text'}
                      </div>
                    </td>
                    <td className="px-3 py-3 align-top text-xs text-slate-700 max-w-md">
                      {rec.textContent}
                    </td>
                    <td className="px-3 py-3 align-top">
                      {isEditing ? (
                        <div className="flex flex-col gap-2">
                          <label className="text-xs text-slate-600">
                            Speed:
                            <input
                              type="number"
                              step="0.1"
                              min={0.5}
                              max={2.0}
                              value={editSpeedRate}
                              onChange={(e) =>
                                setEditSpeedRate(Number.parseFloat(e.target.value) || 1.0)
                              }
                              className="ml-1 w-16 rounded border border-slate-300 px-1.5 py-0.5 text-xs"
                            />
                          </label>
                          <label className="sr-only" htmlFor={`r29-status-${idStr}`}>
                            Status
                          </label>
                          <select
                            id={`r29-status-${idStr}`}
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
                            {rec.speedRate}x · v{rec.version ?? 1}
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
