import React, { useCallback, useEffect, useState } from 'react';
import {
  Batch8AuthConfig,
  Batch8UiState,
  DesktopAppRecord,
  R39_ENDPOINT,
  desktopAppApi,
  getUiStateBadgeClasses,
  isBatch8ApiError,
} from './batch8Api';

interface R39DesktopAppPanelProps {
  auth: Batch8AuthConfig;
}

const PLATFORM_OPTIONS = ['MACOS_ARM64', 'MACOS_X64', 'WINDOWS_X64', 'WINDOWS_ARM64', 'LINUX_APPIMAGE', 'LINUX_DEB'];
const CHANNEL_OPTIONS = ['STABLE', 'BETA', 'CANARY', 'LTS'];
const STATUS_OPTIONS = ['PENDING', 'SIGNED', 'RELEASED', 'DEGRADED', 'YANKED', 'ARCHIVED'];

export default function R39DesktopAppPanel({ auth }: R39DesktopAppPanelProps) {
  const [items, setItems] = useState<DesktopAppRecord[]>([]);
  const [uiState, setUiState] = useState<Batch8UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('');
  const [errorMessage, setErrorMessage] = useState<string>('');
  const [correlationId, setCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Create form fields
  const [platformTarget, setPlatformTarget] = useState<string>('MACOS_ARM64');
  const [releaseChannel, setReleaseChannel] = useState<string>('STABLE');
  const [semver, setSemver] = useState<string>('3.1.0');
  const [minOsVersion, setMinOsVersion] = useState<string>('macOS 13.0');
  const [artifactUrl, setArtifactUrl] = useState<string>(
    'https://releases.example.com/desktop/stirling-3.1.0-arm64.dmg',
  );
  const [artifactSha256, setArtifactSha256] = useState<string>(
    'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
  );
  const [status, setStatus] = useState<string>('RELEASED');

  // Inline edit state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editReleaseChannel, setEditReleaseChannel] = useState<string>('STABLE');
  const [editSemver, setEditSemver] = useState<string>('3.1.0');
  const [editStatus, setEditStatus] = useState<string>('RELEASED');

  const loadRecords = useCallback(
    async (preserveSuccessBanner = false) => {
      setUiState('loading');
      setErrorMessage('');
      if (!preserveSuccessBanner) {
        setStatusMessage('');
      }
      try {
        const res = await desktopAppApi.list(auth);
        setItems(res.data);
        setCorrelationId(res.correlationId);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage(
            'Desktop release service responded in degraded mode; showing latest artifacts.',
          );
        } else if (res.data.length === 0) {
          setUiState('empty');
        } else {
          setUiState(preserveSuccessBanner ? 'success' : 'active');
        }
      } catch (err) {
        if (isBatch8ApiError(err)) {
          setCorrelationId(err.correlationId);
          setErrorMessage(err.message);
          setUiState(err.degraded ? 'degraded' : 'error');
        } else {
          setErrorMessage(
            err instanceof Error ? err.message : 'Failed to load desktop application releases.',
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
    if (!semver.trim() || !minOsVersion.trim() || !artifactUrl.trim() || !artifactSha256.trim()) {
      setErrorMessage('Semver, minimum OS version, artifact URL, and SHA-256 digest are required.');
      setUiState('error');
      return;
    }

    setSubmitting(true);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await desktopAppApi.create(auth, {
        platformTarget,
        releaseChannel,
        semver: semver.trim(),
        minOsVersion: minOsVersion.trim(),
        artifactUrl: artifactUrl.trim(),
        artifactSha256: artifactSha256.trim(),
        status,
      });
      setCorrelationId(res.correlationId);
      setStatusMessage(
        `Created desktop release ${platformTarget} v${semver.trim()} (${releaseChannel}).`,
      );
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to create desktop application release.',
        );
        setUiState('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const startEdit = (item: DesktopAppRecord) => {
    setEditingId(item.id);
    setEditReleaseChannel(item.releaseChannel || 'STABLE');
    setEditSemver(item.semver || '3.1.0');
    setEditStatus(item.status || 'RELEASED');
    setErrorMessage('');
  };

  const handleUpdate = async (item: DesktopAppRecord) => {
    if (!editSemver.trim()) {
      setErrorMessage('Semver is required.');
      setUiState('error');
      return;
    }

    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await desktopAppApi.update(auth, item.id, {
        expectedVersion: item.version ?? 0,
        releaseChannel: editReleaseChannel,
        semver: editSemver.trim(),
        status: editStatus,
      });
      setCorrelationId(res.correlationId);
      setEditingId(null);
      setStatusMessage(`Updated desktop release "${item.platformTarget}" to status ${editStatus}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to update desktop application release.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (item: DesktopAppRecord) => {
    setBusyId(item.id);
    setErrorMessage('');
    setStatusMessage('');
    try {
      const res = await desktopAppApi.remove(auth, item.id);
      setCorrelationId(res.correlationId);
      if (editingId === item.id) {
        setEditingId(null);
      }
      setStatusMessage(`Deleted desktop release "${item.platformTarget}" v${item.semver}.`);
      await loadRecords(true);
    } catch (err) {
      if (isBatch8ApiError(err)) {
        setCorrelationId(err.correlationId);
        setErrorMessage(err.message);
        setUiState(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorMessage(
          err instanceof Error ? err.message : 'Failed to delete desktop application release.',
        );
        setUiState('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r39-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r39-heading" className="text-lg font-semibold text-slate-900">
            R43-F39 — Standalone Desktop Application
          </h2>
          <p className="font-mono text-xs text-slate-500">{R39_ENDPOINT}</p>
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
        aria-label="Create desktop application release"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-2"
      >
        <div>
          <label htmlFor="r39-platform-target" className="block text-xs font-semibold text-slate-700">
            Platform Target
          </label>
          <select
            id="r39-platform-target"
            value={platformTarget}
            onChange={(e) => setPlatformTarget(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {PLATFORM_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r39-release-channel" className="block text-xs font-semibold text-slate-700">
            Release Channel
          </label>
          <select
            id="r39-release-channel"
            value={releaseChannel}
            onChange={(e) => setReleaseChannel(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          >
            {CHANNEL_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {opt}
              </option>
            ))}
          </select>
        </div>

        <div>
          <label htmlFor="r39-semver" className="block text-xs font-semibold text-slate-700">
            Semver
          </label>
          <input
            id="r39-semver"
            type="text"
            required
            value={semver}
            onChange={(e) => setSemver(e.target.value)}
            placeholder="3.1.0"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r39-min-os-version" className="block text-xs font-semibold text-slate-700">
            Minimum OS Version
          </label>
          <input
            id="r39-min-os-version"
            type="text"
            required
            value={minOsVersion}
            onChange={(e) => setMinOsVersion(e.target.value)}
            placeholder="macOS 13.0"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r39-artifact-url" className="block text-xs font-semibold text-slate-700">
            Artifact URL
          </label>
          <input
            id="r39-artifact-url"
            type="url"
            required
            value={artifactUrl}
            onChange={(e) => setArtifactUrl(e.target.value)}
            placeholder="https://releases.example.com/desktop/stirling-3.1.0-arm64.dmg"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-xs text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div className="md:col-span-2">
          <label htmlFor="r39-artifact-sha256" className="block text-xs font-semibold text-slate-700">
            Artifact SHA-256 Digest
          </label>
          <input
            id="r39-artifact-sha256"
            type="text"
            required
            value={artifactSha256}
            onChange={(e) => setArtifactSha256(e.target.value)}
            placeholder="64-character lowercase hex SHA-256 digest"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 font-mono text-xs text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r39-status" className="block text-xs font-semibold text-slate-700">
            Status
          </label>
          <select
            id="r39-status"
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

        <div className="flex items-end justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Release'}
          </button>
        </div>
      </form>

      <div aria-label="Desktop application releases list" className="space-y-3">
        {uiState === 'loading' && items.length === 0 && (
          <p className="rounded-lg border border-blue-100 bg-blue-50 px-4 py-6 text-center text-sm text-blue-800">
            Loading desktop application releases...
          </p>
        )}

        {uiState === 'empty' && items.length === 0 && (
          <p className="rounded-lg border border-dashed border-slate-300 bg-slate-50 px-4 py-8 text-center text-sm text-slate-600">
            No desktop application releases registered yet. Use the form above to publish one.
          </p>
        )}

        {items.length > 0 && (
          <div className="overflow-x-auto rounded-lg border border-slate-200">
            <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
              <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
                <tr>
                  <th scope="col" className="px-4 py-3">Platform</th>
                  <th scope="col" className="px-4 py-3">Channel &amp; Semver</th>
                  <th scope="col" className="px-4 py-3">Min OS</th>
                  <th scope="col" className="px-4 py-3">Artifact &amp; SHA-256</th>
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
                        <div>{item.platformTarget}</div>
                        <div className="font-mono text-xs text-slate-500">{item.id}</div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <div className="flex flex-col gap-1">
                            <label htmlFor={`r39-edit-channel-${item.id}`} className="sr-only">
                              Release channel
                            </label>
                            <select
                              id={`r39-edit-channel-${item.id}`}
                              value={editReleaseChannel}
                              onChange={(e) => setEditReleaseChannel(e.target.value)}
                              className="rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            >
                              {CHANNEL_OPTIONS.map((opt) => (
                                <option key={opt} value={opt}>
                                  {opt}
                                </option>
                              ))}
                            </select>
                            <label htmlFor={`r39-edit-semver-${item.id}`} className="sr-only">
                              Semver
                            </label>
                            <input
                              id={`r39-edit-semver-${item.id}`}
                              type="text"
                              value={editSemver}
                              onChange={(e) => setEditSemver(e.target.value)}
                              className="w-24 rounded border border-slate-300 bg-white px-2 py-1 text-xs text-slate-900"
                            />
                          </div>
                        ) : (
                          <div>
                            <span className="inline-block rounded bg-slate-100 px-2 py-0.5 text-xs text-slate-700">
                              {item.releaseChannel}
                            </span>
                            <div className="mt-0.5 font-mono text-xs text-slate-800">
                              v{item.semver}
                            </div>
                          </div>
                        )}
                      </td>
                      <td className="px-4 py-3 text-xs text-slate-700">{item.minOsVersion}</td>
                      <td className="px-4 py-3">
                        <div
                          className="max-w-xs truncate font-mono text-xs text-slate-700"
                          title={item.artifactUrl}
                        >
                          {item.artifactUrl}
                        </div>
                        <div
                          className="max-w-xs truncate font-mono text-xs text-slate-500"
                          title={item.artifactSha256}
                        >
                          sha256: {item.artifactSha256}
                        </div>
                      </td>
                      <td className="px-4 py-3">
                        {isEditing ? (
                          <>
                            <label htmlFor={`r39-edit-status-${item.id}`} className="sr-only">
                              Release status
                            </label>
                            <select
                              id={`r39-edit-status-${item.id}`}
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
