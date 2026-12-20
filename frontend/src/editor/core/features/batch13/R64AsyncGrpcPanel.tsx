import React, { useCallback, useEffect, useState } from 'react';
import {
  AsyncGrpcRecord,
  Batch13AuthConfig,
  Batch13UiState,
  R64_ENDPOINT,
  asyncGrpcApi,
  getUiStateBadgeClasses,
  isBatch13ApiError,
} from './batch13Api';

interface R64AsyncGrpcPanelProps {
  auth: Batch13AuthConfig;
}

const PROTOCOL_PROFILE_OPTIONS = [
  'GRPC_BIDI_STREAM',
  'GRPC_UNARY_ASYNC',
  'S3_MULTIPART_EVENT',
  'SQS_PRESIGNED_BATCH',
];
const STATUS_OPTIONS = ['PENDING', 'ACTIVE', 'COMPLETED', 'DEGRADED', 'ARCHIVED'];

export default function R64AsyncGrpcPanel({ auth }: R64AsyncGrpcPanelProps) {
  const [items, setItems] = useState<AsyncGrpcRecord[]>([]);
  const [uiState, setUiState] = useState<Batch13UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [channelName, setChannelName] = useState<string>('ingest-grpc-us-east');
  const [protocolProfile, setProtocolProfile] = useState<string>('GRPC_BIDI_STREAM');
  const [maxConcurrency, setMaxConcurrency] = useState<string>('256');
  const [enablePresignedS3, setEnablePresignedS3] = useState<boolean>(true);
  const [strictBackpressure, setStrictBackpressure] = useState<boolean>(true);
  const [status, setStatus] = useState<string>('ACTIVE');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editProtocolProfile, setEditProtocolProfile] = useState<string>('GRPC_BIDI_STREAM');
  const [editMaxConcurrency, setEditMaxConcurrency] = useState<string>('256');
  const [editStatus, setEditStatus] = useState<string>('ACTIVE');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await asyncGrpcApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Async gRPC/S3 service responded in degraded mode; showing latest records.',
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
            err instanceof Error ? err.message : 'Failed to load async gRPC/S3 channels.',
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
    const parsedConcurrency = Number.parseInt(maxConcurrency, 10);

    if (!channelName.trim()) {
      setErrorMessage('Channel name is required.');
      setUiState('error');
      return;
    }
    if (!Number.isFinite(parsedConcurrency) || parsedConcurrency < 1 || parsedConcurrency > 10000) {
      setErrorMessage('Max concurrency must be an integer between 1 and 10000.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await asyncGrpcApi.create(auth, {
        channelName: channelName.trim(),
        protocolProfile,
        maxConcurrency: parsedConcurrency,
        enablePresignedS3,
        strictBackpressure,
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(`Created async gRPC/S3 channel "${channelName.trim()}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create async gRPC/S3 channel.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: AsyncGrpcRecord) => {
    setEditingId(item.id);
    setEditProtocolProfile(item.protocolProfile || 'GRPC_BIDI_STREAM');
    setEditMaxConcurrency(String(item.maxConcurrency ?? 256));
    setEditStatus(item.status || 'ACTIVE');
    setErrorMessage('');
  };

  const handleUpdate = async (item: AsyncGrpcRecord) => {
    const parsedConcurrency = Number.parseInt(editMaxConcurrency, 10);
    if (!Number.isFinite(parsedConcurrency) || parsedConcurrency < 1 || parsedConcurrency > 10000) {
      setErrorMessage('Max concurrency must be an integer between 1 and 10000.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await asyncGrpcApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        protocolProfile: editProtocolProfile,
        maxConcurrency: parsedConcurrency,
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated async gRPC/S3 channel "${item.channelName}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update async gRPC/S3 channel.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: AsyncGrpcRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await asyncGrpcApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted async gRPC/S3 channel "${item.channelName}".`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch13ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete async gRPC/S3 channel.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r64-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r64-heading" className="text-lg font-semibold text-slate-900">
            R43-F64 — High-Throughput Async gRPC/S3 API
          </h2>
          <p className="font-mono text-xs text-slate-500">{R64_ENDPOINT}</p>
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
        aria-label="Create async gRPC/S3 channel"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r64-channel-name" className="block text-xs font-semibold text-slate-700">
            Channel Name
          </label>
          <input
            id="r64-channel-name"
            type="text"
            required
            value={channelName}
            onChange={(e) => setChannelName(e.target.value)}
            placeholder="ingest-grpc-us-east"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r64-protocol-profile" className="block text-xs font-semibold text-slate-700">
            Protocol Profile
          </label>
          <select
            id="r64-protocol-profile"
            value={protocolProfile}
            onChange={(e) => setProtocolProfile(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {PROTOCOL_PROFILE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r64-max-concurrency" className="block text-xs font-semibold text-slate-700">
            Max Concurrency (1–10000)
          </label>
          <input
            id="r64-max-concurrency"
            type="number"
            min={1}
            max={10000}
            required
            value={maxConcurrency}
            onChange={(e) => setMaxConcurrency(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r64-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r64-status"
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
            <label htmlFor="r64-presigned-s3" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r64-presigned-s3"
                type="checkbox"
                checked={enablePresignedS3}
                onChange={(e) => setEnablePresignedS3(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Enable Presigned S3 Payloads
            </label>

            <label htmlFor="r64-backpressure" className="inline-flex items-center gap-2 text-xs font-semibold text-slate-700">
              <input
                id="r64-backpressure"
                type="checkbox"
                checked={strictBackpressure}
                onChange={(e) => setStrictBackpressure(e.target.checked)}
                className="h-4 w-4 rounded border-slate-300 text-indigo-600 focus:ring-indigo-500"
              />
              Strict Backpressure
            </label>
          </div>

          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Channel'}
          </button>
        </div>
      </form>

      <div aria-label="Async gRPC/S3 channels list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading async gRPC/S3 channels...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No async gRPC/S3 channels configured yet. Use the form above to add one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Channel Name</th>
                  <th scope="col" className="px-4 py-3">Protocol Profile</th>
                  <th scope="col" className="px-4 py-3">Concurrency</th>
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
                        <div>{item.channelName}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r64-edit-protocol-${item.id}`} className="sr-only">
                              Protocol profile
                            </label>
                            <select
                              id={`r64-edit-protocol-${item.id}`}
                              value={editProtocolProfile}
                              onChange={(e) => setEditProtocolProfile(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {PROTOCOL_PROFILE_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.protocolProfile}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r64-edit-concurrency-${item.id}`} className="sr-only">
                              Max concurrency
                            </label>
                            <input
                              id={`r64-edit-concurrency-${item.id}`}
                              type="number"
                              min={1}
                              max={10000}
                              value={editMaxConcurrency}
                              onChange={(e) => setEditMaxConcurrency(e.target.value)}
                              className="w-20 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </>
                        ) : (
                          <span className="font-mono text-xs text-slate-800">
                            {item.maxConcurrency}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 font-mono text-xs text-slate-700">
                        {item.enablePresignedS3 ? 'presigned-s3' : 'inline'}
                        {item.strictBackpressure ? ' · backpressure' : ''}
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r64-edit-status-${item.id}`} className="sr-only">
                              Channel status
                            </label>
                            <select
                              id={`r64-edit-status-${item.id}`}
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
