import { useState, useEffect, useCallback, type FormEvent } from 'react';
import {
  batch5Fetch,
  Batch5ApiError,
  extractList,
  getUiStatusBadgeClasses,
  type Batch5AuthConfig,
  type Batch5UiStatus,
} from './batch5Api';

const ENDPOINT = '/api/v2/rj_stirling_pdf/r11-crdt-multiplayer-co-editing-presence';

export interface CrdtRoomRecord {
  id: string;
  documentId: string;
  roomName: string;
  stateVector: Record<string, number> | string;
  activeEditors: string[] | number;
  version: number;
  status?: string;
  updatedAt?: string;
}

interface R22CrdtCollabPanelProps {
  auth: Batch5AuthConfig;
}

function parseStateVectorInput(raw: string): Record<string, number> | string {
  const trimmed = raw.trim();
  if (!trimmed) {
    return {};
  }
  try {
    const parsed = JSON.parse(trimmed) as unknown;
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as Record<string, number>;
    }
  } catch {
    // Fall back to plain string if backend accepts serialized vector string
  }
  return trimmed;
}

function formatStateVector(sv: Record<string, number> | string | undefined): string {
  if (!sv) return '{}';
  return typeof sv === 'string' ? sv : JSON.stringify(sv);
}

function formatActiveEditors(editors: string[] | number | undefined): string {
  if (Array.isArray(editors)) {
    return editors.length > 0 ? editors.join(', ') : 'None';
  }
  if (typeof editors === 'number') {
    return `${editors} active`;
  }
  return 'None';
}

export function R22CrdtCollabPanel({ auth }: R22CrdtCollabPanelProps) {
  const [rooms, setRooms] = useState<CrdtRoomRecord[]>([]);
  const [uiStatus, setUiStatus] = useState<Batch5UiStatus>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading CRDT co-editing rooms...');
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [lastCorrelationId, setLastCorrelationId] = useState<string>('');
  const [busyId, setBusyId] = useState<string | null>(null);

  // Create form state
  const [documentId, setDocumentId] = useState<string>('doc-contract-2026');
  const [roomName, setRoomName] = useState<string>('legal-review-room');
  const [stateVectorInput, setStateVectorInput] = useState<string>('{"client-alpha":1}');
  const [activeEditorsInput, setActiveEditorsInput] = useState<string>('alice, bob');
  const [submitting, setSubmitting] = useState<boolean>(false);

  // Delta PATCH form state
  const [deltaRoomId, setDeltaRoomId] = useState<string | null>(null);
  const [deltaExpectedVersion, setDeltaExpectedVersion] = useState<string>('0');
  const [deltaClientId, setDeltaClientId] = useState<string>('client-alpha');
  const [deltaClockValue, setDeltaClockValue] = useState<string>('2');
  const [deltaEditorId, setDeltaEditorId] = useState<string>('alice');

  const evaluateRoomStatus = useCallback(
    (list: CrdtRoomRecord[], apiDegraded: boolean): { status: Batch5UiStatus; msg: string } => {
      if (apiDegraded) {
        return {
          status: 'degraded',
          msg: `Presence sync degraded (${list.length} rooms loaded).`,
        };
      }
      if (list.length === 0) {
        return {
          status: 'empty',
          msg: 'No active CRDT multiplayer rooms for this tenant.',
        };
      }
      const hasDegradedRoom = list.some((r) => r.status?.toLowerCase() === 'degraded');
      if (hasDegradedRoom) {
        return {
          status: 'degraded',
          msg: `One or more CRDT rooms report degraded replication across ${list.length} rooms.`,
        };
      }
      return {
        status: 'active',
        msg: `${list.length} CRDT co-editing ${list.length === 1 ? 'room' : 'rooms'} synchronized.`,
      };
    },
    []
  );

  const loadRooms = useCallback(
    async (preserveSuccess = false) => {
      setUiStatus('loading');
      setErrorBanner(null);
      try {
        const res = await batch5Fetch<unknown>(ENDPOINT, auth, { method: 'GET' });
        const list = extractList<CrdtRoomRecord>(res.data);
        setRooms(list);
        setLastCorrelationId(res.correlationId);
        if (!preserveSuccess) {
          const next = evaluateRoomStatus(list, res.degraded);
          setUiStatus(next.status);
          setStatusMessage(next.msg);
        }
      } catch (err) {
        if (err instanceof Batch5ApiError) {
          setLastCorrelationId(err.correlationId);
          setErrorBanner(`[${err.code}] ${err.message}`);
          setUiStatus(err.degraded ? 'degraded' : 'error');
          setStatusMessage(err.degraded ? 'CRDT presence service degraded.' : 'Failed to load CRDT rooms.');
        } else {
          setErrorBanner('Unexpected error loading CRDT rooms.');
          setUiStatus('error');
          setStatusMessage('Failed to load CRDT rooms.');
        }
      }
    },
    [auth, evaluateRoomStatus]
  );

  useEffect(() => {
    void loadRooms(false);
  }, [loadRooms]);

  const handleCreate = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setSubmitting(true);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const editors = activeEditorsInput
        .split(',')
        .map((s) => s.trim())
        .filter((s) => s.length > 0);
      const payload = {
        documentId: documentId.trim(),
        roomName: roomName.trim(),
        stateVector: parseStateVectorInput(stateVectorInput),
        activeEditors: editors,
      };
      const res = await batch5Fetch<CrdtRoomRecord>(ENDPOINT, auth, {
        method: 'POST',
        body: payload,
      });
      setLastCorrelationId(res.correlationId);
      setStatusMessage(`Created CRDT room "${payload.roomName}" for document "${payload.documentId}".`);
      await loadRooms(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to create CRDT room.');
        setUiStatus('error');
      }
    } finally {
      setSubmitting(false);
    }
  };

  const openDeltaEditor = (room: CrdtRoomRecord) => {
    setDeltaRoomId(room.id);
    setDeltaExpectedVersion(String(room.version ?? 0));
    setDeltaClientId('client-alpha');
    setDeltaClockValue(String((room.version ?? 0) + 1));
    setDeltaEditorId(
      Array.isArray(room.activeEditors) && room.activeEditors.length > 0
        ? room.activeEditors[0]
        : 'editor-1'
    );
  };

  const handleApplyDelta = async (e: FormEvent<HTMLFormElement>, id: string) => {
    e.preventDefault();
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const payload = {
        expectedVersion: Number(deltaExpectedVersion),
        clientId: deltaClientId.trim(),
        clockValue: Number(deltaClockValue),
        editorId: deltaEditorId.trim(),
      };
      const res = await batch5Fetch<CrdtRoomRecord>(
        `${ENDPOINT}/${encodeURIComponent(id)}/delta`,
        auth,
        {
          method: 'PATCH',
          body: payload,
        }
      );
      setLastCorrelationId(res.correlationId);
      setDeltaRoomId(null);
      setStatusMessage(
        `Applied CRDT delta (client=${payload.clientId}, clock=${payload.clockValue}) to room "${id}".`
      );
      await loadRooms(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to apply CRDT delta.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorBanner(null);
    setUiStatus('loading');
    try {
      const res = await batch5Fetch<void>(`${ENDPOINT}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      setLastCorrelationId(res.correlationId);
      if (deltaRoomId === id) {
        setDeltaRoomId(null);
      }
      setStatusMessage(`Deleted CRDT room "${id}".`);
      await loadRooms(true);
      setUiStatus('success');
    } catch (err) {
      if (err instanceof Batch5ApiError) {
        setLastCorrelationId(err.correlationId);
        setErrorBanner(`[${err.code}] ${err.message}`);
        setUiStatus(err.degraded ? 'degraded' : 'error');
      } else {
        setErrorBanner('Failed to delete CRDT room.');
        setUiStatus('error');
      }
    } finally {
      setBusyId(null);
    }
  };

  return (
    <section
      aria-labelledby="r22-heading"
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <header className="flex flex-wrap items-start justify-between gap-4 border-b border-slate-200 pb-4">
        <div>
          <h2 id="r22-heading" className="text-xl font-semibold text-slate-900">
            R43-F22: R11 CRDT Multiplayer Co-Editing &amp; Presence
          </h2>
          <p className="mt-1 text-sm text-slate-600">
            Create collaborative document rooms, merge Lamport/vector clock deltas, and monitor active editors.
          </p>
        </div>
        <div className="flex items-center gap-3">
          <span
            role="status"
            aria-live="polite"
            className={`inline-flex items-center rounded-full border px-3 py-1 text-xs font-semibold uppercase tracking-wide ${getUiStatusBadgeClasses(uiStatus)}`}
          >
            State: {uiStatus}
          </span>
          <button
            type="button"
            onClick={() => void loadRooms(false)}
            disabled={uiStatus === 'loading'}
            className="rounded-lg border border-slate-300 bg-white px-3 py-1.5 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            Refresh
          </button>
        </div>
      </header>

      <div
        role="status"
        aria-live="polite"
        className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-slate-50 px-4 py-2.5 text-sm text-slate-700"
      >
        <span>{statusMessage}</span>
        {lastCorrelationId && (
          <span className="font-mono text-xs text-slate-500">
            Correlation: {lastCorrelationId}
          </span>
        )}
      </div>

      {errorBanner && (
        <div
          role="alert"
          aria-live="assertive"
          className="rounded-lg border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800"
        >
          {errorBanner}
        </div>
      )}

      <form
        onSubmit={(e) => void handleCreate(e)}
        aria-label="Create CRDT co-editing room"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-4"
      >
        <div className="md:col-span-4">
          <h3 className="text-sm font-semibold text-slate-800">Create CRDT Room</h3>
        </div>
        <div>
          <label htmlFor="r22-doc-id" className="block text-xs font-medium text-slate-700">
            Document ID
          </label>
          <input
            id="r22-doc-id"
            type="text"
            required
            value={documentId}
            onChange={(e) => setDocumentId(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r22-room-name" className="block text-xs font-medium text-slate-700">
            Room Name
          </label>
          <input
            id="r22-room-name"
            type="text"
            required
            value={roomName}
            onChange={(e) => setRoomName(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r22-state-vector" className="block text-xs font-medium text-slate-700">
            State Vector (JSON)
          </label>
          <input
            id="r22-state-vector"
            type="text"
            required
            value={stateVectorInput}
            onChange={(e) => setStateVectorInput(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 font-mono text-sm text-slate-900"
          />
        </div>
        <div>
          <label htmlFor="r22-active-editors" className="block text-xs font-medium text-slate-700">
            Active Editors (comma-separated)
          </label>
          <input
            id="r22-active-editors"
            type="text"
            value={activeEditorsInput}
            onChange={(e) => setActiveEditorsInput(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900"
          />
        </div>
        <div className="md:col-span-4 flex justify-end">
          <button
            type="submit"
            disabled={submitting}
            className="rounded-lg bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            {submitting ? 'Creating...' : 'Create Room'}
          </button>
        </div>
      </form>

      {uiStatus === 'loading' && rooms.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading CRDT rooms...
        </div>
      ) : rooms.length === 0 ? (
        <div role="status" className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No CRDT rooms exist yet. Create a room above to start multiplayer co-editing.
        </div>
      ) : (
        <div className="overflow-x-auto rounded-lg border border-slate-200">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs font-semibold uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-4 py-3">Room / Document</th>
                <th scope="col" className="px-4 py-3">State Vector</th>
                <th scope="col" className="px-4 py-3">Active Editors</th>
                <th scope="col" className="px-4 py-3">Version</th>
                <th scope="col" className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-200 bg-white">
              {rooms.map((room) => {
                const isEditingDelta = deltaRoomId === room.id;
                return (
                  <tr key={room.id}>
                    <td className="px-4 py-3">
                      <div className="font-medium text-slate-900">{room.roomName}</div>
                      <div className="font-mono text-xs text-slate-500">{room.documentId}</div>
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-700">
                      {formatStateVector(room.stateVector)}
                    </td>
                    <td className="px-4 py-3 text-slate-700">
                      {formatActiveEditors(room.activeEditors)}
                    </td>
                    <td className="px-4 py-3 font-mono text-xs text-slate-600">v{room.version ?? 0}</td>
                    <td className="px-4 py-3 text-right">
                      {isEditingDelta ? (
                        <form
                          onSubmit={(e) => void handleApplyDelta(e, room.id)}
                          aria-label={`Apply CRDT delta to room ${room.roomName}`}
                          className="flex flex-wrap items-center justify-end gap-2"
                        >
                          <label className="sr-only" htmlFor={`r22-ver-${room.id}`}>Expected Version</label>
                          <input
                            id={`r22-ver-${room.id}`}
                            type="number"
                            value={deltaExpectedVersion}
                            onChange={(e) => setDeltaExpectedVersion(e.target.value)}
                            title="Expected Version"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r22-client-${room.id}`}>Client ID</label>
                          <input
                            id={`r22-client-${room.id}`}
                            type="text"
                            required
                            value={deltaClientId}
                            onChange={(e) => setDeltaClientId(e.target.value)}
                            placeholder="clientId"
                            title="Client ID"
                            className="w-24 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r22-clock-${room.id}`}>Clock Value</label>
                          <input
                            id={`r22-clock-${room.id}`}
                            type="number"
                            required
                            value={deltaClockValue}
                            onChange={(e) => setDeltaClockValue(e.target.value)}
                            title="Clock Value"
                            className="w-16 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <label className="sr-only" htmlFor={`r22-editor-${room.id}`}>Editor ID</label>
                          <input
                            id={`r22-editor-${room.id}`}
                            type="text"
                            required
                            value={deltaEditorId}
                            onChange={(e) => setDeltaEditorId(e.target.value)}
                            placeholder="editorId"
                            title="Editor ID"
                            className="w-24 rounded border border-slate-300 px-2 py-1 text-xs"
                          />
                          <button
                            type="submit"
                            disabled={busyId === room.id}
                            className="rounded bg-indigo-600 px-2.5 py-1 text-xs font-semibold text-white hover:bg-indigo-700 disabled:opacity-50"
                          >
                            Apply Delta
                          </button>
                          <button
                            type="button"
                            onClick={() => setDeltaRoomId(null)}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Cancel
                          </button>
                        </form>
                      ) : (
                        <div className="flex justify-end gap-2">
                          <button
                            type="button"
                            onClick={() => openDeltaEditor(room)}
                            disabled={busyId === room.id}
                            className="rounded border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-50"
                          >
                            Merge Delta
                          </button>
                          <button
                            type="button"
                            onClick={() => void handleDelete(room.id)}
                            disabled={busyId === room.id}
                            className="rounded border border-red-200 bg-red-50 px-2.5 py-1 text-xs font-medium text-red-700 hover:bg-red-100 disabled:opacity-50"
                          >
                            Delete
                          </button>
                        </div>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

export default R22CrdtCollabPanel;
