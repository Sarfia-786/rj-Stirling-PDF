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

export interface E2eeVaultRecord {
  id: string;
  vaultName: string;
  ciphertextB64: string;
  ivB64: string;
  aadTag: string;
  keyFingerprintSha256: string;
  relationTuples: string[];
  version?: number;
  status?: string;
}

interface R18E2eeVaultPanelProps {
  auth: Batch4AuthConfig;
}

export default function R18E2eeVaultPanel({ auth }: R18E2eeVaultPanelProps) {
  const [items, setItems] = useState<E2eeVaultRecord[]>([]);
  const [uiState, setUiState] = useState<Batch4UiState>('loading');
  const [statusMessage, setStatusMessage] = useState<string>('Loading E2EE vault records...');
  const [apiError, setApiError] = useState<Batch4ApiError | null>(null);
  const [busy, setBusy] = useState<boolean>(false);

  // Create form state
  const [vaultName, setVaultName] = useState<string>('');
  const [ciphertextB64, setCiphertextB64] = useState<string>('ZW5jcnlwdGVkLXBheWxvYWQ=');
  const [ivB64, setIvB64] = useState<string>('MTIzNDU2Nzg5MDEy');
  const [aadTag, setAadTag] = useState<string>('tenant:default:vault:v1');
  const [keyFingerprintSha256, setKeyFingerprintSha256] = useState<string>(
    'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
  );
  const [relationTuplesInput, setRelationTuplesInput] = useState<string>(
    'vault:doc1#owner@user:alice,vault:doc1#viewer@group:audit',
  );

  // Rotate (PATCH) state
  const [rotateId, setRotateId] = useState<string | null>(null);
  const [rotateVersion, setRotateVersion] = useState<string>('1');
  const [rotateCiphertextB64, setRotateCiphertextB64] = useState<string>('cm90YXRlZC1jaXBoZXJ0ZXh0');
  const [rotateIvB64, setRotateIvB64] = useState<string>('OTg3NjU0MzIxMDk4');
  const [rotateFingerprint, setRotateFingerprint] = useState<string>(
    '9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08',
  );

  const loadVaults = useCallback(
    async (preserveSuccessMessage?: string) => {
      setBusy(true);
      setUiState('loading');
      setApiError(null);
      try {
        const res = await batch4Fetch<unknown>(BATCH4_ENDPOINTS.r18E2eeVault, auth, {
          method: 'GET',
        });
        const list = extractList<E2eeVaultRecord>(res.data);
        setItems(list);
        if (res.degraded) {
          setUiState('degraded');
          setStatusMessage('Vault service operating in degraded mode (KMS attestation delayed).');
        } else if (preserveSuccessMessage) {
          setUiState('success');
          setStatusMessage(preserveSuccessMessage);
        } else if (list.length === 0) {
          setUiState('empty');
          setStatusMessage('No zero-knowledge E2EE vault entries found.');
        } else {
          setUiState('active');
          setStatusMessage(`Loaded ${list.length} E2EE vault entr${list.length === 1 ? 'y' : 'ies'}.`);
        }
      } catch (err) {
        if (isBatch4ApiError(err)) {
          setApiError(err);
          setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
          setStatusMessage(err.message);
        } else {
          setUiState('error');
          setStatusMessage('Failed to load E2EE vault entries.');
        }
      } finally {
        setBusy(false);
      }
    },
    [auth],
  );

  useEffect(() => {
    void loadVaults();
  }, [loadVaults]);

  const handleCreate = async (e: FormEvent) => {
    e.preventDefault();
    if (!vaultName.trim()) {
      setUiState('error');
      setStatusMessage('Vault name is required.');
      return;
    }
    setBusy(true);
    setApiError(null);
    const relationTuples = relationTuplesInput
      .split(',')
      .map((t) => t.trim())
      .filter(Boolean);

    try {
      await batch4Fetch<E2eeVaultRecord>(BATCH4_ENDPOINTS.r18E2eeVault, auth, {
        method: 'POST',
        body: {
          vaultName: vaultName.trim(),
          ciphertextB64: ciphertextB64.trim(),
          ivB64: ivB64.trim(),
          aadTag: aadTag.trim(),
          keyFingerprintSha256: keyFingerprintSha256.trim(),
          relationTuples,
        },
      });
      const createdName = vaultName.trim();
      setVaultName('');
      await loadVaults(`Stored encrypted vault entry "${createdName}".`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to store E2EE vault entry.');
      }
      setBusy(false);
    }
  };

  const openRotateForm = (record: E2eeVaultRecord) => {
    setRotateId(record.id);
    setRotateVersion(String(record.version ?? 1));
    setRotateCiphertextB64(record.ciphertextB64 || 'cm90YXRlZC1jaXBoZXJ0ZXh0');
    setRotateIvB64(record.ivB64 || 'OTg3NjU0MzIxMDk4');
    setRotateFingerprint(record.keyFingerprintSha256 || '');
  };

  const handleRotate = async (e: FormEvent) => {
    e.preventDefault();
    if (!rotateId) return;
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<E2eeVaultRecord>(
        `${BATCH4_ENDPOINTS.r18E2eeVault}/${encodeURIComponent(rotateId)}/rotate`,
        auth,
        {
          method: 'PATCH',
          body: {
            expectedVersion: Number.parseInt(rotateVersion, 10) || 1,
            ciphertextB64: rotateCiphertextB64.trim(),
            ivB64: rotateIvB64.trim(),
            keyFingerprintSha256: rotateFingerprint.trim(),
          },
        },
      );
      const rotatedId = rotateId;
      setRotateId(null);
      await loadVaults(`Rotated E2EE key & ciphertext for vault ${rotatedId}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to rotate vault ciphertext.');
      }
      setBusy(false);
    }
  };

  const handleDelete = async (id: string) => {
    setBusy(true);
    setApiError(null);
    try {
      await batch4Fetch<void>(`${BATCH4_ENDPOINTS.r18E2eeVault}/${encodeURIComponent(id)}`, auth, {
        method: 'DELETE',
      });
      if (rotateId === id) {
        setRotateId(null);
      }
      await loadVaults(`Deleted E2EE vault entry ${id}.`);
    } catch (err) {
      if (isBatch4ApiError(err)) {
        setApiError(err);
        setUiState(err.code === 'RATE_LIMITED' ? 'degraded' : 'error');
        setStatusMessage(err.message);
      } else {
        setUiState('error');
        setStatusMessage('Unable to delete E2EE vault entry.');
      }
      setBusy(false);
    }
  };

  return (
    <section
      aria-labelledby="r18-heading"
      aria-busy={busy}
      className="space-y-6 rounded-xl border border-slate-200 bg-white p-6 shadow-sm"
    >
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 pb-4">
        <div>
          <h2 id="r18-heading" className="text-lg font-semibold text-slate-900">
            R43-F18: R08 Zero-Knowledge E2EE Sensitive Vault Mode
          </h2>
          <p className="text-sm text-slate-600">
            Store client-encrypted blobs, AAD tags, ReBAC relation tuples, and rotate ciphertexts.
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
            onClick={() => void loadVaults()}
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
        aria-label="Create E2EE vault entry"
        className="grid grid-cols-1 gap-4 rounded-lg border border-slate-200 bg-slate-50 p-4 md:grid-cols-3"
      >
        <div>
          <label htmlFor="r18-vault-name" className="block text-xs font-medium text-slate-700">
            Vault Name
          </label>
          <input
            id="r18-vault-name"
            type="text"
            required
            value={vaultName}
            onChange={(e) => setVaultName(e.target.value)}
            placeholder="tax-filings-2026"
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r18-ciphertext" className="block text-xs font-medium text-slate-700">
            Ciphertext (Base64)
          </label>
          <input
            id="r18-ciphertext"
            type="text"
            required
            value={ciphertextB64}
            onChange={(e) => setCiphertextB64(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r18-iv" className="block text-xs font-medium text-slate-700">
            IV (Base64)
          </label>
          <input
            id="r18-iv"
            type="text"
            required
            value={ivB64}
            onChange={(e) => setIvB64(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r18-aad" className="block text-xs font-medium text-slate-700">
            AAD Tag
          </label>
          <input
            id="r18-aad"
            type="text"
            required
            value={aadTag}
            onChange={(e) => setAadTag(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>

        <div>
          <label htmlFor="r18-fingerprint" className="block text-xs font-medium text-slate-700">
            Key Fingerprint (SHA-256)
          </label>
          <input
            id="r18-fingerprint"
            type="text"
            required
            value={keyFingerprintSha256}
            onChange={(e) => setKeyFingerprintSha256(e.target.value)}
            className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
          />
        </div>

        <div className="flex items-end gap-2">
          <div className="flex-1">
            <label htmlFor="r18-tuples" className="block text-xs font-medium text-slate-700">
              Relation Tuples (comma-separated)
            </label>
            <input
              id="r18-tuples"
              type="text"
              value={relationTuplesInput}
              onChange={(e) => setRelationTuplesInput(e.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-xs text-slate-900"
            />
          </div>
          <button
            type="submit"
            disabled={busy}
            className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
          >
            Seal Vault
          </button>
        </div>
      </form>

      {rotateId && (
        <form
          onSubmit={handleRotate}
          aria-label="Rotate E2EE vault key"
          className="grid grid-cols-1 gap-3 rounded-lg border border-indigo-200 bg-indigo-50 p-4 md:grid-cols-5"
        >
          <div>
            <label htmlFor="r18-rot-ver" className="block text-xs font-medium text-indigo-900">
              Expected Version
            </label>
            <input
              id="r18-rot-ver"
              type="number"
              min={1}
              required
              value={rotateVersion}
              onChange={(e) => setRotateVersion(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 text-sm text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r18-rot-ct" className="block text-xs font-medium text-indigo-900">
              New Ciphertext (B64)
            </label>
            <input
              id="r18-rot-ct"
              type="text"
              required
              value={rotateCiphertextB64}
              onChange={(e) => setRotateCiphertextB64(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r18-rot-iv" className="block text-xs font-medium text-indigo-900">
              New IV (B64)
            </label>
            <input
              id="r18-rot-iv"
              type="text"
              required
              value={rotateIvB64}
              onChange={(e) => setRotateIvB64(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
            />
          </div>

          <div>
            <label htmlFor="r18-rot-fp" className="block text-xs font-medium text-indigo-900">
              New Key Fingerprint
            </label>
            <input
              id="r18-rot-fp"
              type="text"
              required
              value={rotateFingerprint}
              onChange={(e) => setRotateFingerprint(e.target.value)}
              className="mt-1 w-full rounded-md border border-indigo-300 bg-white px-2.5 py-1.5 font-mono text-xs text-slate-900"
            />
          </div>

          <div className="flex items-end gap-2">
            <button
              type="submit"
              disabled={busy}
              className="rounded-md bg-indigo-600 px-3 py-1.5 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
            >
              Rotate Key
            </button>
            <button
              type="button"
              onClick={() => setRotateId(null)}
              className="rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-700 hover:bg-slate-50"
            >
              Cancel
            </button>
          </div>
        </form>
      )}

      {uiState === 'loading' && items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          Loading encrypted vault entries...
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-lg border border-dashed border-slate-300 p-8 text-center text-sm text-slate-500">
          No zero-knowledge vault entries stored. Seal a new client-encrypted payload above.
        </div>
      ) : (
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-slate-200 text-left text-sm">
            <thead className="bg-slate-50 text-xs uppercase text-slate-600">
              <tr>
                <th scope="col" className="px-3 py-2">Vault</th>
                <th scope="col" className="px-3 py-2">AAD / Fingerprint</th>
                <th scope="col" className="px-3 py-2">Relation Tuples</th>
                <th scope="col" className="px-3 py-2">Version</th>
                <th scope="col" className="px-3 py-2 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 bg-white">
              {items.map((item) => (
                <tr key={item.id}>
                  <td className="px-3 py-2 font-medium text-slate-900">
                    {item.vaultName}
                    <div className="text-xs font-normal text-slate-500">{item.id}</div>
                  </td>
                  <td className="px-3 py-2 font-mono text-xs text-slate-700">
                    <div>{item.aadTag}</div>
                    <div className="truncate max-w-xs text-slate-500">{item.keyFingerprintSha256}</div>
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-600">
                    {Array.isArray(item.relationTuples)
                      ? item.relationTuples.join(', ')
                      : String(item.relationTuples ?? '')}
                  </td>
                  <td className="px-3 py-2 text-xs text-slate-700">v{item.version ?? 1}</td>
                  <td className="px-3 py-2 text-right">
                    <div className="inline-flex gap-2">
                      <button
                        type="button"
                        onClick={() => openRotateForm(item)}
                        disabled={busy}
                        className="rounded border border-indigo-200 bg-indigo-50 px-2 py-1 text-xs font-medium text-indigo-700 hover:bg-indigo-100 disabled:opacity-50"
                      >
                        Rotate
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
