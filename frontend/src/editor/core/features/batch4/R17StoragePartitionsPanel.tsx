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

export interface StoragePartitionRecord {
  id: string;
  logicalTable: string;
  shardCount: number;
  timeRangeKey: string;
  storageTier: string;
  retentionDays: number;
  backupStatus?: string;
  detail?: string;
  version?: number;
}

interface R17StoragePartitionsPanelProps {
  auth: Batch4AuthConfig;
}

export default function R17StoragePartitionsPanel({ auth }: R17StoragePartitionsPanelProps) {
  const [items, setItems] = useState<StoragePartitionRecord[]>([]);
  const [uiState, setUiState] = useState<Batch4UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading storage partitions...');
  const [apiError, setApiError] = useState<Batch4ApiError | null>(null);
  const [busy, setBusy] = useState<boolean>(false);

  // Create form state
  const [logicalTable, setLogicalTable] = useState<string>('');
  const [shardCount, setShardCount] = useState<string>('8');
  const [timeRangeKey, setTimeRangeKey] = useState<string>('2026-Q4');
  const [storageTier, setStorageTier] = useState<string>('HOT_SSD');
  const [retentionDays, setRetentionDays] = useState<string>('90');

  // Update (PATCH) form state
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editBackupStatus, setEditBackupStatus] = useState<string>('VERIFIED');
  const [editDetail, setEditDetail] = useState<string>('Snapshot checksum validated');
  const [editVersion, setEditVersion] = useState<string>('1');

  const loadPartitions = useCallback(
    async (preserveSuccessMessage?: string) => {
      setBusy(true);
      setUiState('loading');
      setApiError(null);
      try {
        const res = await batch4Fetch<unknown>(BATCH4_ENDPOINTS.r17StoragePartitions, auth, {
          method: 'GET',
        });
        const list = extractList<StoragePartitionRecord>(res.data);
        setItems(list);
        const hasDegradedBackup = list.some(
          (p) => (p.backupStatus ?? '').toUpperCase() === 'DEGRADED' || (p.backupStatus ?? '').toUpperCase() === 'FAILED',
        );
        if (res.degraded || hasDegradedBackup) {
          setUiState('degraded');
          setStatusMessage('One or more partitions or storage backends are in a degraded state.');
        } else if (preserveSuccessMessage) {
          setUiState('success');
          setStatusMessage(preserveSuccessMessage);
        } else if (list.length === 0) {
          setUiState('empty');
          setStatusMessage('No storage partitions configured yet.');
        } else {
          setUiState('active');
          setStatusMessage(`Loaded ${list.length} partition polic${list.length === 1 ? 'y' : 'ies'}.`);
        }
      } catch (err) {
        if (isBatch4ApiError(err)) {
          setApiError(err);
          setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
          setStatusMessage(err.message);
        } else {
          setUiState('error');
          setStatusMessage('Failed to load storage partitions.');
        }
      } finally {
        setBusy(false);
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadPartitions();
  }, [loadPartitions]);

  const handleCreate = async (e: FormEvent) => {
    e.preventDefault();
    if (!logicalTable.trim()) {
      setUiState('error');
      setStatusMessage('Logical table name is required.');
      return;
    }
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<StoragePartitionRecord>(BATCH4_ENDPOINTS.r17StoragePartitions, auth, {
        method: 'POST',
        body: {
          logicalTable: logicalTable.trim(),
          shardCount: Math.max(1, Number.parseInt(shardCount, 10) || 1),
          timeRangeKey: timeRangeKey.trim(),
          storageTier: storageTier.trim(),
          retentionDays: Math.max(1, Number.parseInt(retentionDays, 10) || 30),
        },
      });
      const createdName = logicalTable.trim();
      setLogicalTable('');
      await loadPartitions(`Created partition policy for "${createdName}".`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to create storage partition.');
      }
      setBusy(false);
    }
  };

  const openEditForm = (record: StoragePartitionRecord) => {
    setEditingId(record.id);
    setEditBackupStatus(record.backupStatus || 'VERIFIED');
    setEditDetail(record.detail || 'Backup verified');
    setEditVersion(String(record.version ?? 1));
  };

  const handleUpdate = async (e: FormEvent) => {
    e.preventDefault();
    if (!editingId) return;
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<StoragePartitionRecord>(
        `${BATCH4_ENDPOINTS.r17StoragePartitions}/${encodeURIComponent(editingId)}`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: Number.parseInt(editVersion, 10) || 1,
            backupStatus: editBackupStatus.trim(),
            detail: editDetail.trim(),
          },
        },
      );
      const updatedId = editingId;
      setEditingId(null);
      await loadPartitions(`Updated backup status for partition ${updatedId}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to update storage partition.');
      }
      setBusy(false);
    }
  };

  const handleDelete = async (id: string) => {
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<void>(
        `${BATCH4_ENDPOINTS.r17StoragePartitions}/${encodeURIComponent(id)}`,
        auth,
        { method: 'DELETE' },
      );
      if (editingId === id) {
        setEditingId(null);
      }
      await loadPartitions(`Deleted storage partition ${id}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to delete storage partition.');
      }
      setBusy(false);
    }
  };

  return (
    <section
      aria-labelledby="r17-heading"
      aria-busy={busy}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r17-heading" className="text-lg font-semibold text-slate-900">
            R43-F17: Postgres/Object-Store Partitioning &amp; Backup
          </h2>
          <p className="text-sm text-slate-600">
            Configure table sharding, storage tiers, retention windows, and backup verification.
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
            onClick={() => void loadPartitions()}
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
        aria-label="Create storage partition policy"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-5"
      >
        <div>
          <label htmlFor="r17-logical-table" className="block text-xs font-medium text-slate-700">
            Logical Table
          </label>
          <input
            id="r17-logical-table"
            type="text"
            required
            value={logicalTable}
            onChange={(e) => setLogicalTable(e.target.value)}
            placeholder="pdf_audit_events"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        <div>
          <label htmlFor="r17-shard-count" className="block text-xs font-medium text-slate-700">
            Shard Count
          </label>
          <input
            id="r17-shard-count"
            type="number"
            min={1}
            max={1024}
            required
            value={shardCount}
            onChange={(e) => setShardCount(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r17-time-range" className="block text-xs font-medium text-slate-700">
            Time Range Key
          </label>
          <input
            id="r17-time-range"
            type="text"
            required
            value={timeRangeKey}
            onChange={(e) => setTimeRangeKey(e.target.value)}
            placeholder="2026-Q4"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r17-tier" className="block text-xs font-medium text-slate-700">
            Storage Tier
          </label>
          <select
            id="r17-tier"
            value={storageTier}
            onChange={(e) => setStorageTier(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          >
            <option value="HOT_SSD">HOT_SSD</option>
            <option value="WARM_OBJECT">WARM_OBJECT</option>
            <option value="COLD_ARCHIVE">COLD_ARCHIVE</option>
          </select>
        </div>

        <div className="flex items-end gap-2">
          <div className="flex-1">
            <label htmlFor="r17-retention" className="block text-xs font-medium text-slate-700">
              Retention (d)
            </label>
            <input
              id="r17-retention"
              type="number"
              min={1}
              max={3650}
              required
              value={retentionDays}
              onChange={(e) => setRetentionDays(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>
          <button
            type="submit"
            disabled={busy}
            className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            Add Partition
          </button>
        </div>
      </form>

      {editingId && (
        <form
          onSubmit={handleUpdate}
          aria-label="Update partition backup status"
          className="grid grid-cols-1 gap-3 rounded-lg border border-indigo-200 bg-indigo-50 p-4 md:grid-cols-4"
        >
          <div>
            <label htmlFor="r17-edit-status" className="block text-xs font-medium text-indigo-900">
              Backup Status ({editingId})
            </label>
            <select
              id="r17-edit-status"
              value={editBackupStatus}
              onChange={(e) => setEditBackupStatus(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            >
              <option value="PENDING">PENDING</option>
              <option value="RUNNING">RUNNING</option>
              <option value="VERIFIED">VERIFIED</option>
              <option value="DEGRADED">DEGRADED</option>
              <option value="FAILED">FAILED</option>
            </select>
          </div>

          <div>
            <label htmlFor="r17-edit-detail" className="block text-xs font-medium text-indigo-900">
              Backup Detail
            </label>
            <input
              id="r17-edit-detail"
              type="text"
              required
              value={editDetail}
              onChange={(e) => setEditDetail(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r17-edit-ver" className="block text-xs font-medium text-indigo-900">
              Expected Version
            </label>
            <input
              id="r17-edit-ver"
              type="number"
              min={1}
              required
              value={editVersion}
              onChange={(e) => setEditVersion(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div className="flex items-end gap-2">
            <button
              type="submit"
              disabled={busy}
              className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
            >
              Save Update
            </button>
            <button
              type="button"
              onClick={() => setEditingId(null)}
              className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-700 hover:bg-slate-50"
            >
              Cancel
            </button>
          </div>
        </form>
      )}

      {uiState === 'loading' && items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading partition and backup policies...
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No partitions defined. Create a table partition policy above.
        </div>
      ) : (
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Logical Table</th>
                <th scope="col" className="px-3 py-2">Shards / Range</th>
                <th scope="col" className="px-3 py-2">Tier / Retention</th>
                <th scope="col" className="px-3 py-2">Backup Status</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {items.map((item) => (
                <tr key={item.id}>
                  <td className="px-3 py-2 font-medium text-slate-900">
                    {item.logicalTable}
                    <div className="text-xs font-normal text-slate-500">{item.id}</div>
                  </td>
                  <td className="px-3 py-2 text-slate-700">
                    {item.shardCount} shards · {item.timeRangeKey}
                  </td>
                  <td className="px-3 py-2 text-slate-700">
                    {item.storageTier} · {item.retentionDays}d
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-700">
                    <span className="font-medium">{item.backupStatus ?? 'PENDING'}</span> (v{item.version ?? 1})
                    {item.detail && <div className="text-slate-500">{item.detail}</div>}
                  </td>
                  <td className="px-3 py-2 text-right">
                    <div className="inline-flex gap-2">
                      <button
                        type="button"
                        onClick={() => openEditForm(item)}
                        disabled={busy}
                        className="rounded border border-indigo-200 bg-indigo-50 px-2 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100 disabled:opacity-50"
                      >
                        Update Backup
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
